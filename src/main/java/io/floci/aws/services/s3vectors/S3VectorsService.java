package io.floci.aws.services.s3vectors;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonDocuments;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SignedMarkers;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.s3vectors.model.TextSearchConfiguration;
import io.floci.aws.services.s3vectors.model.VectorBucket;
import io.floci.aws.services.s3vectors.model.VectorBucketLogging;
import io.floci.aws.services.s3vectors.model.VectorData;
import io.floci.aws.services.s3vectors.model.VectorIndex;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static io.floci.aws.core.common.Strings.blankToNull;

@ApplicationScoped
public class S3VectorsService implements StoredResourceArns {

    /**
     * S3 Vectors' naming rules, the same for a bucket and an index (measured on AWS): labels of lowercase letters,
     * numbers and hyphens that begin and end with a letter or number, joined by single dots; not an IPv4 address, and
     * without S3's reserved prefix {@code sthree-} or suffixes {@code -s3alias} and {@code --x-s3}.
     */
    private static final Pattern NAME =
            Pattern.compile("[a-z0-9]([a-z0-9-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)*");
    private static final Pattern IPV4_ADDRESS = Pattern.compile("[0-9]{1,3}(\\.[0-9]{1,3}){3}");
    /** S3 Vectors' not-found messages (measured on AWS). */
    private static final String NO_SUCH_BUCKET = "The specified vector bucket could not be found";
    private static final String NO_SUCH_INDEX = "The specified index could not be found";
    /** S3 Vectors' messages for a create under a name already taken (measured on AWS). */
    private static final String BUCKET_EXISTS = "A vector bucket with the specified name already exists";
    private static final String INDEX_EXISTS = "An index with the specified name already exists";
    private static final Logger LOG = Logger.getLogger(S3VectorsService.class);
    private static final Pattern TAG_CHARACTERS = Pattern.compile("[\\p{L}\\p{Z}\\p{N}_.:/=+\\-@]*");
    /** What a vector bucket's ARN resource starts with, its name following. */
    private static final String BUCKET_RESOURCE = "bucket/";
    /** What follows a bucket's ARN in the ARN of one of its indexes, the index's name following. */
    static final String INDEX_SEGMENT = "/index/";

    static final String CLASSIC = "CLASSIC";
    static final String ENHANCED = "ENHANCED";
    /** A bucket created from this day on is {@code ENHANCED}, its indexes included; an older one can be either. */
    private static final Instant ENHANCED_SINCE = Instant.parse("2026-09-30T00:00:00Z");
    private static final int CLASSIC_METADATA_BYTES = 40 * 1024;
    private static final int ENHANCED_METADATA_BYTES = 100 * 1024;
    private static final int CLASSIC_FILTERABLE_BYTES = 2 * 1024;
    private static final int ENHANCED_FILTERABLE_BYTES = 40 * 1024;
    /** The longest {@code nextToken} the model lets a query give; a longer cursor is kept and named by its digest. */
    private static final int MAX_QUERY_TOKEN = 4096;
    private static final int FILTERABLE_STRING_BYTES = 2 * 1024;

    private final AccountAwareStorageBackend<VectorBucket> store;
    private final RegionResolver regionResolver;
    private final Clock clock;
    /** Keeps the principals a bucket policy names by unique id; none outside a running emulator. */
    private final IamService iamService;
    private final SignedMarkers queryMarkers = new SignedMarkers(MAX_QUERY_TOKEN);
    // Bounded, stable monitors also serialize deletion and recreation of the same bucket.
    private final Object[] bucketLocks = new Object[256];

    @Inject
    public S3VectorsService(StorageFactory factory, RegionResolver regionResolver, IamService iamService) {
        this(factory, regionResolver, Clock.systemUTC(), iamService);
    }

    public S3VectorsService(StorageFactory factory, RegionResolver regionResolver) {
        this(factory, regionResolver, Clock.systemUTC());
    }

    S3VectorsService(StorageFactory factory, RegionResolver regionResolver, Clock clock) {
        this(factory, regionResolver, clock, null);
    }

    S3VectorsService(StorageFactory factory, RegionResolver regionResolver, Clock clock, IamService iamService) {
        this.iamService = iamService;
        this.store = factory.create("s3vectors", "s3vectors.json",
                new TypeReference<Map<String, VectorBucket>>() {});
        this.regionResolver = regionResolver;
        this.clock = clock;
        for (int i = 0; i < bucketLocks.length; i++) {
            bucketLocks[i] = new Object();
        }
    }

    private String buildStorageKey(String region, String bucketName) {
        return region + "::" + bucketName;
    }

    private Object lockFor(String bucketName, String region) {
        String key = store.accountId() + "/" + buildStorageKey(region, bucketName);
        return bucketLocks[Math.floorMod(key.hashCode(), bucketLocks.length)];
    }

    private String buildBucketArn(String region, String bucketName) {
        return regionResolver.buildArn("s3vectors", region, BUCKET_RESOURCE + bucketName);
    }

    private String buildIndexArn(String region, String bucketName, String indexName) {
        return buildBucketArn(region, bucketName) + INDEX_SEGMENT + indexName;
    }

    public VectorBucket createVectorBucket(String bucketName, Object encryptionConfiguration, String region) {
        return createVectorBucket(bucketName, encryptionConfiguration, Map.of(), region);
    }

    public VectorBucket createVectorBucket(String bucketName, Object encryptionConfiguration,
                                          Map<String, String> tags, String region) {
        requireValidName(bucketName, "vectorBucketName", "Invalid vector bucket name");
        validateTags(tags);
        synchronized (lockFor(bucketName, region)) {
            String key = buildStorageKey(region, bucketName);
            if (store.get(key).isPresent()) {
                throw new AwsException("ConflictException", BUCKET_EXISTS, 409);
            }
            String arn = buildBucketArn(region, bucketName);
            VectorBucket bucket = new VectorBucket(bucketName, arn,
                    encryptionConfiguration != null ? encryptionConfiguration : Map.of("sseType", "AES256"));
            bucket.setCreationTime(clock.instant());
            bucket.setDefaultIndexMode(modeAtCreation(bucket));
            bucket.setTags(new ConcurrentHashMap<>(tags));
            store.put(key, bucket);
            LOG.infov("Created Vector Bucket: {0} in region {1}", bucketName, region);
            return bucket;
        }
    }

    public VectorBucket getVectorBucket(String bucketName, String region) {
        return findVectorBucket(bucketName, region).orElseThrow(() ->
                new AwsException("NotFoundException", NO_SUCH_BUCKET, 404));
    }

    public List<VectorBucket> listVectorBuckets(String region) {
        String prefix = region + "::";
        return store.keys().stream().filter(key -> key.startsWith(prefix))
                .flatMap(key -> findVectorBucket(key.substring(prefix.length()), region).stream())
                .sorted(Comparator.comparing(VectorBucket::getVectorBucketName))
                .collect(Collectors.toList());
    }

    private Optional<VectorBucket> findVectorBucket(String bucketName, String region) {
        synchronized (lockFor(bucketName, region)) {
            String key = buildStorageKey(region, bucketName);
            return store.get(key).map(bucket -> {
                if (backfillLegacyMetadata(bucket)) {
                    store.put(key, bucket);
                }
                return bucket;
            });
        }
    }

    private boolean backfillLegacyMetadata(VectorBucket bucket) {
        boolean changed = false;
        Instant migrationTime = clock.instant();
        if (bucket.getCreationTime() == null) {
            // Stored before Floci recorded creation times, so it counts as created before the ENHANCED mode.
            bucket.setCreationTime(migrationTime.isBefore(ENHANCED_SINCE) ? migrationTime
                    : ENHANCED_SINCE.minusSeconds(1));
            changed = true;
        }
        if (bucket.getEncryptionConfiguration() == null) {
            bucket.setEncryptionConfiguration(Map.of("sseType", "AES256"));
            changed = true;
        }
        if (bucket.getDefaultIndexMode() == null) {
            bucket.setDefaultIndexMode(modeAtCreation(bucket));
            changed = true;
        }
        for (VectorIndex index : bucket.getIndexes().values()) {
            if (index.getIndexMode() == null) {
                index.setIndexMode(bucket.getDefaultIndexMode());
                index.setLargeFilterableMetadata(index.getVectors().values().stream().anyMatch(vector ->
                        jsonBytes(filterableMetadata(index, vector.getMetadata())) > CLASSIC_FILTERABLE_BYTES));
                changed = true;
            }
            if (index.getCreationTime() == null) {
                index.setCreationTime(migrationTime);
                changed = true;
            }
            if (index.getEncryptionConfiguration() == null) {
                index.setEncryptionConfiguration(bucket.getEncryptionConfiguration());
                changed = true;
            }
        }
        return changed;
    }

    private static String modeAtCreation(VectorBucket bucket) {
        return bucket.getCreationTime().isBefore(ENHANCED_SINCE) ? CLASSIC : ENHANCED;
    }

    private static void requireModeOfBucket(VectorBucket bucket, String mode) {
        if (CLASSIC.equals(mode) && ENHANCED.equals(modeAtCreation(bucket))) {
            throw new AwsException("ValidationException",
                    "The CLASSIC index mode requires a vector bucket created before September 30, 2026", 400);
        }
    }

    /** Sets the mode of the indexes created in the bucket from now on. */
    public void putDefaultIndexMode(String bucketName, String mode, String region) {
        synchronized (lockFor(bucketName, region)) {
            VectorBucket bucket = getVectorBucket(bucketName, region);
            requireModeOfBucket(bucket, mode);
            bucket.setDefaultIndexMode(mode);
            store.put(buildStorageKey(region, bucketName), bucket);
        }
    }

    public void updateIndexMode(String bucketName, String indexName, String mode, String region) {
        synchronized (lockFor(bucketName, region)) {
            VectorBucket bucket = getVectorBucket(bucketName, region);
            VectorIndex index = getIndex(bucket, indexName);
            requireModeOfBucket(bucket, mode);
            if (CLASSIC.equals(mode) && index.isLargeFilterableMetadata()) {
                throw new AwsException("ValidationException",
                        "The index has accepted filterable metadata larger than 2 KB per vector", 400);
            }
            if (CLASSIC.equals(mode) && !index.getTextSearchConfigurations().isEmpty()) {
                throw new AwsException("ValidationException",
                        "The index has text search configurations, which need the ENHANCED mode", 400);
            }
            index.setIndexMode(mode);
            store.put(buildStorageKey(region, bucketName), bucket);
        }
    }

    /** Sets where the bucket's server access logs go, or with null turns them off. */
    public void putLogging(String bucketName, VectorBucketLogging logging, String region) {
        synchronized (lockFor(bucketName, region)) {
            VectorBucket bucket = getVectorBucket(bucketName, region);
            bucket.setLogging(logging);
            store.put(buildStorageKey(region, bucketName), bucket);
        }
    }

    /** The vector bucket {@code bucketName}, or empty when the request's account has none of that name. */
    Optional<VectorBucket> existingBucket(String bucketName, String region) {
        return store.get(buildStorageKey(region, bucketName));
    }

    /**
     * Makes the keys of {@code add} full-text searchable, or those of {@code delete} no longer so: one of the two is
     * null. The vectors are searched as they are stored, so an added key has nothing to build and is active at once.
     */
    public VectorIndex updateTextSearch(String bucketName, String indexName, List<TextSearchConfiguration> add,
                                        List<String> delete, String region) {
        if ((add == null) == (delete == null)) {
            throw new AwsException("ValidationException", "Must specify either add or delete, but not both", 400);
        }
        return setTextSearch(bucketName, indexName, region, current -> {
            List<TextSearchConfiguration> next = new ArrayList<>(current);
            if (add != null) {
                next.addAll(add);
                return next;
            }
            S3VectorsTextSearch.requireDistinct(delete, Function.identity());
            for (String key : delete) {
                if (!next.removeIf(configuration -> configuration.metadataKey().equals(key))) {
                    throw new AwsException("ValidationException",
                            "The metadata key " + key + " is not full-text searchable", 400);
                }
            }
            return next;
        });
    }

    /** Makes the keys of {@code configurations} the only full-text searchable ones of the index. */
    public void replaceTextSearch(String bucketName, String indexName, List<TextSearchConfiguration> configurations,
                                  String region) {
        setTextSearch(bucketName, indexName, region, current -> configurations);
    }

    private VectorIndex setTextSearch(String bucketName, String indexName, String region,
                                      UnaryOperator<List<TextSearchConfiguration>> change) {
        synchronized (lockFor(bucketName, region)) {
            VectorBucket bucket = getVectorBucket(bucketName, region);
            VectorIndex index = getIndex(bucket, indexName);
            List<TextSearchConfiguration> next = change.apply(index.getTextSearchConfigurations());
            requireTextSearch(index, next);
            index.setTextSearchConfigurations(List.copyOf(next));
            store.put(buildStorageKey(region, bucketName), bucket);
            return index;
        }
    }

    /** Refuses {@code configurations} the index can't have as its full-text searchable keys. */
    public void requireTextSearch(VectorIndex index, List<TextSearchConfiguration> configurations) {
        if (!configurations.isEmpty()) {
            requireTextSearchMode(index);
        }
        S3VectorsTextSearch.checkConfigurations(configurations);
    }

    static void requireTextSearchMode(VectorIndex index) {
        if (!ENHANCED.equals(index.getIndexMode())) {
            throw new AwsException("ValidationException",
                    "Full-text search requires an index in the ENHANCED mode", 400);
        }
    }

    public void deleteVectorBucket(String bucketName, String region) {
        synchronized (lockFor(bucketName, region)) {
            String key = buildStorageKey(region, bucketName);
            VectorBucket bucket = store.get(key).orElseThrow(() ->
                    new AwsException("NotFoundException", NO_SUCH_BUCKET, 404));

            if (!bucket.getIndexes().isEmpty()) {
                throw new AwsException("ConflictException", "The vector bucket " + bucketName + " is not empty.", 409);
            }
            store.delete(key);
            LOG.infov("Deleted Vector Bucket: {0}", bucketName);
        }
    }

    public void putVectorBucketPolicy(String bucketName, String bucketArn, String policy, String region) {
        ResolvedBucket target = resolvePolicyBucket(bucketName, bucketArn, region);
        validatePolicyDocument(policy);
        synchronized (lockFor(target.bucketName(), target.region())) {
            VectorBucket bucket = getVectorBucket(target.bucketName(), target.region());
            bucket.setPolicy(policy);
            bucket.setPolicyPrincipalIds(iamService == null ? null : iamService.keptPolicyPrincipals(policy));
            store.put(buildStorageKey(target.region(), target.bucketName()), bucket);
            LOG.infov("Put policy on Vector Bucket: {0} in region {1}", target.bucketName(), target.region());
        }
    }

    public String getVectorBucketPolicy(String bucketName, String bucketArn, String region) {
        ResolvedBucket target = resolvePolicyBucket(bucketName, bucketArn, region);
        synchronized (lockFor(target.bucketName(), target.region())) {
            VectorBucket bucket = getVectorBucket(target.bucketName(), target.region());
            if (bucket.getPolicy() == null) {
                throw new AwsException("NotFoundException",
                        "The vector bucket policy for " + target.bucketName() + " does not exist.", 404);
            }
            return policyAsKept(bucket);
        }
    }

    public void deleteVectorBucketPolicy(String bucketName, String bucketArn, String region) {
        ResolvedBucket target = resolvePolicyBucket(bucketName, bucketArn, region);
        synchronized (lockFor(target.bucketName(), target.region())) {
            VectorBucket bucket = getVectorBucket(target.bucketName(), target.region());
            if (bucket.getPolicy() != null) {
                bucket.setPolicy(null);
                bucket.setPolicyPrincipalIds(null);
                store.put(buildStorageKey(target.region(), target.bucketName()), bucket);
            }
            LOG.infov("Deleted policy from Vector Bucket: {0} in region {1}", target.bucketName(), target.region());
        }
    }

    /**
     * As {@link #bucketTarget}, for the policy calls, which have always checked the bucket's name, first: by name or
     * in its ARN.
     */
    private ResolvedBucket resolvePolicyBucket(String bucketName, String bucketArn, String region) {
        String name = blankToNull(bucketName);
        String arn = blankToNull(bucketArn);
        requireBucketChoice(name, arn);
        return inRequestScope(resolveBucket(name, arn, region, regionResolver::partitionForRegion, "ValidationException"),
                region);
    }

    /**
     * The vector bucket a request names, by {@code vectorBucketName} or by {@code vectorBucketArn}, refused as S3
     * Vectors refuses a request that gives neither or both. The name is read as given, as CreateVectorBucket takes
     * it, so a bucket it made stays reachable by its name and by the ARN it was given. An ARN outside the request's
     * partition, Region or account is refused ({@link #inRequestScope}).
     */
    public ResolvedBucket bucketTarget(String bucketName, String bucketArn, String region) {
        String name = blankToNull(bucketName);
        String arn = blankToNull(bucketArn);
        requireBucketChoice(name, arn);
        if (arn == null) {
            return new ResolvedBucket(name, region, null);
        }
        return inRequestScope(bucketOfArn(arn, arnParts(arn, false, "ValidationException"),
                regionResolver::partitionForRegion, "ValidationException"), region);
    }

    /** S3 Vectors' refusal of a request that names a bucket by neither its name nor its ARN, or by both. */
    private static void requireBucketChoice(String name, String arn) {
        if ((name == null) == (arn == null)) {
            throw new AwsException("ValidationException",
                    "Must specify either vectorBucketName or vectorBucketArn but not both", 400);
        }
    }

    /**
     * Refuses, as S3 Vectors does (measured on AWS), a bucket an ARN names outside the request's partition, Region or
     * account: another partition or Region with a ValidationException, the partition first, and another account with
     * an AccessDeniedException that carries no message. A bucket named by its name is the request's own.
     */
    private ResolvedBucket inRequestScope(ResolvedBucket resolved, String region) {
        if (resolved.accountId() == null) {
            return resolved;
        }
        if (!regionResolver.partitionForRegion(resolved.region()).equals(regionResolver.partitionForRegion(region))) {
            throw new AwsException("ValidationException", "Unexpected value for ARN partition component", 400);
        }
        if (!region.equals(resolved.region())) {
            throw new AwsException("ValidationException", "Unexpected value for ARN region component", 400);
        }
        if (!store.accountId().equals(resolved.accountId())) {
            throw new AwsException("AccessDeniedException", "", 403);
        }
        return resolved;
    }

    /**
     * Refuses, on create, a name S3 Vectors refuses (measured on AWS): one of fewer than 3 or more than 63 characters
     * with its length message, any other outside its naming rules with {@code invalidMessage}, "Invalid vector bucket
     * name" or "Invalid index name". A name left out is taken as before.
     */
    private static void requireValidName(String name, String member, String invalidMessage) {
        if (name == null) {
            return;
        }
        if (!hasValidLength(name)) {
            throw new AwsException("ValidationException", "1 validation error detected. Value with length "
                    + name.length() + " at '/" + member
                    + "' failed to satisfy constraint: Member must have length between 3 and 63, inclusive", 400);
        }
        if (!followsNamingRules(name)) {
            throw new AwsException("ValidationException", invalidMessage, 400);
        }
    }

    private static boolean hasValidLength(String name) {
        return name.length() >= 3 && name.length() <= 63;
    }

    private static boolean followsNamingRules(String name) {
        return NAME.matcher(name).matches() && !IPV4_ADDRESS.matcher(name).matches() && !name.startsWith("sthree-")
                && !name.endsWith("-s3alias") && !name.endsWith("--x-s3");
    }

    public static ResolvedBucket resolveBucket(String bucketName, String bucketArn,
                                               String defaultRegion, Function<String, String> partitionForRegion,
                                               String errorCode) {
        if ((bucketName == null) == (bucketArn == null)) {
            throw new AwsException(errorCode,
                    "Specify exactly one of VectorBucketName or VectorBucketArn.", 400);
        }
        if (bucketArn == null) {
            return new ResolvedBucket(checkName(bucketName, "VectorBucketName", errorCode, false),
                    defaultRegion, null);
        }
        String[] parts = arnParts(bucketArn, false, errorCode);
        checkName(parts[1], "VectorBucketArn bucket name", errorCode, false);
        return bucketOfArn(bucketArn, parts, partitionForRegion, errorCode);
    }

    /**
     * The bucket an S3 Vectors ARN names, a bucket's or an index's, given its {@link #arnParts}: the ARN must name a
     * Region and an account, in the Region's partition.
     */
    private static ResolvedBucket bucketOfArn(String arn, String[] parts, Function<String, String> partitionForRegion,
                                              String errorCode) {
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        if (parsed.region().isEmpty() || parsed.accountId().isEmpty()
                || !partitionForRegion.apply(parsed.region()).equals(parsed.partition())) {
            throw new AwsException(errorCode, "Invalid S3 Vectors ARN: " + arn, 400);
        }
        return new ResolvedBucket(parts[1], parsed.region(), parsed.accountId());
    }

    /** A name a CloudFormation resource creates its bucket or index under, checked by the naming rules. */
    public static String validateName(String name, String property, String errorCode) {
        return checkName(name, property, errorCode, true);
    }

    /**
     * A name of 3 to 63 characters made of dot-joined labels. One that names a new bucket or index must also follow the
     * rest of the naming rules ({@code creates}); one that refers to a bucket need not, so a bucket an older Floci took
     * under a reserved name, such as {@code sthree-logs}, stays reachable.
     */
    private static String checkName(String name, String property, String errorCode, boolean creates) {
        if (name == null || !hasValidLength(name)
                || !(creates ? followsNamingRules(name) : NAME.matcher(name).matches())) {
            throw new AwsException(errorCode,
                    property + " must be a valid lowercase name of 3 to 63 characters.", 400);
        }
        return name;
    }

    public static String[] arnParts(String arn, boolean index, String errorCode) {
        try {
            AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
            String[] parts = parsed.resource().split("/", -1);
            if (!"s3vectors".equals(parsed.service()) || parts.length != (index ? 4 : 2)
                    || !"bucket".equals(parts[0]) || parts[1].isBlank()
                    || (index && (!"index".equals(parts[2]) || parts[3].isBlank()))) {
                throw new AwsException(errorCode, "Invalid S3 Vectors ARN: " + arn, 400);
            }
            return parts;
        } catch (IllegalArgumentException e) {
            throw new AwsException(errorCode, "Invalid S3 Vectors ARN: " + arn, 400);
        }
    }

    private static void validatePolicyDocument(String policy) {
        if (policy == null || policy.isBlank()) {
            throw new AwsException("ValidationException", "Policy must be a non-empty JSON object.", 400);
        }
        if (!JsonDocuments.isObject(policy)) {
            throw new AwsException("ValidationException", "Policy must be a valid JSON object.", 400);
        }
    }

    public record ResolvedBucket(String bucketName, String region, String accountId) {}

    /** An index a request names: its bucket's name, its own name and the Region it is in. */
    public record ResolvedIndex(String bucketName, String indexName, String region) {}

    public VectorIndex createIndex(String bucketName, String indexName, int dimension, String dataType,
                                   String distanceMetric, List<String> nonFilterableMetadataKeys, String region) {
        return createIndex(bucketName, indexName, dimension, dataType, distanceMetric,
                nonFilterableMetadataKeys, List.of(), null, Map.of(), region);
    }

    public VectorIndex createIndex(String bucketName, String indexName, int dimension, String dataType,
                                   String distanceMetric, List<String> nonFilterableMetadataKeys,
                                   List<TextSearchConfiguration> textSearchConfigurations,
                                   Object encryptionConfiguration, Map<String, String> tags, String region) {
        requireValidName(indexName, "indexName", "Invalid index name");
        validateTags(tags);
        if (dimension < 1 || dimension > 4096) {
            throw new AwsException("ValidationException", "Dimension must be between 1 and 4096.", 400);
        }
        if (!"float32".equals(dataType)) {
            throw new AwsException("ValidationException", "Unsupported dataType: " + dataType + ". Only float32 is supported.", 400);
        }
        if (!"cosine".equals(distanceMetric) && !"euclidean".equals(distanceMetric)) {
            throw new AwsException("ValidationException", "Unsupported distanceMetric: " + distanceMetric + ". Supported metrics are cosine and euclidean.", 400);
        }
        if (nonFilterableMetadataKeys == null || nonFilterableMetadataKeys.size() > 10
                || nonFilterableMetadataKeys.stream().anyMatch(key -> key == null || key.isBlank() || key.length() > 63)
                || new HashSet<>(nonFilterableMetadataKeys).size() != nonFilterableMetadataKeys.size()) {
            throw new AwsException("ValidationException",
                    "NonFilterableMetadataKeys must contain at most 10 unique keys of 1 to 63 characters.", 400);
        }
        S3VectorsTextSearch.checkConfigurations(textSearchConfigurations);

        synchronized (lockFor(bucketName, region)) {
            VectorBucket bucket = getVectorBucket(bucketName, region);
            if (bucket.getIndexes().containsKey(indexName)) {
                throw new AwsException("ConflictException", INDEX_EXISTS, 409);
            }

            String arn = buildIndexArn(region, bucketName, indexName);
            VectorIndex index = new VectorIndex(indexName, arn, bucketName, dimension, dataType, distanceMetric);
            index.setCreationTime(clock.instant());
            index.setNonFilterableMetadataKeys(List.copyOf(nonFilterableMetadataKeys));
            index.setEncryptionConfiguration(encryptionConfiguration != null
                    ? encryptionConfiguration : bucket.getEncryptionConfiguration());
            index.setIndexMode(bucket.getDefaultIndexMode());
            if (!textSearchConfigurations.isEmpty()) {
                requireTextSearchMode(index);
            }
            index.setTextSearchConfigurations(List.copyOf(textSearchConfigurations));
            index.setTags(new ConcurrentHashMap<>(tags));
            bucket.getIndexes().put(indexName, index);
            store.put(buildStorageKey(region, bucketName), bucket);
            LOG.infov("Created Index: {0} in bucket {1}", indexName, bucketName);
            return index;
        }
    }

    public VectorIndex getIndex(String bucketName, String indexName, String region) {
        return getIndex(getVectorBucket(bucketName, region), indexName);
    }

    private VectorIndex getIndex(VectorBucket bucket, String indexName) {
        VectorIndex index = bucket.getIndexes().get(indexName);
        if (index == null) {
            throw new AwsException("NotFoundException", NO_SUCH_INDEX, 404);
        }
        return index;
    }

    public List<VectorIndex> listIndexes(String bucketName, String region) {
        VectorBucket bucket = getVectorBucket(bucketName, region);
        return bucket.getIndexes().values().stream()
                .sorted(Comparator.comparing(VectorIndex::getIndexName))
                .collect(Collectors.toList());
    }

    public void deleteIndex(String bucketName, String indexName, String region) {
        synchronized (lockFor(bucketName, region)) {
            VectorBucket bucket = getVectorBucket(bucketName, region);
            if (!bucket.getIndexes().containsKey(indexName)) {
                throw new AwsException("NotFoundException", NO_SUCH_INDEX, 404);
            }
            bucket.getIndexes().remove(indexName);
            store.put(buildStorageKey(region, bucketName), bucket);
            LOG.infov("Deleted Index: {0}", indexName);
        }
    }

    public void replaceBucketTags(String bucketName, Map<String, String> tags, String region) {
        validateTags(tags);
        synchronized (lockFor(bucketName, region)) {
            VectorBucket bucket = getVectorBucket(bucketName, region);
            bucket.setTags(new ConcurrentHashMap<>(tags));
            store.put(buildStorageKey(region, bucketName), bucket);
        }
    }

    public void replaceIndexTags(String bucketName, String indexName, Map<String, String> tags, String region) {
        validateTags(tags);
        synchronized (lockFor(bucketName, region)) {
            VectorBucket bucket = getVectorBucket(bucketName, region);
            VectorIndex index = getIndex(bucket, indexName);
            index.setTags(new ConcurrentHashMap<>(tags));
            store.put(buildStorageKey(region, bucketName), bucket);
        }
    }

    @Override
    public String namespace() {
        return "s3vectors";
    }

    /** A request names a vector bucket or an index by its name, which its ARN carries whole: nothing to find. */
    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return Optional.empty();
    }

    /**
     * The tags of the vector bucket or the index whose ARN is {@code arn}, in the request's account, where the handlers
     * read: an ARN of another account names none, and an index's ARN names the index's own tags, not its bucket's.
     * The bucket is read in place under the Region the ARN names and its name, a bucket stored before storage was
     * account-aware included, and the bucket or the index matched on the whole ARN. Tags are only ever replaced by a
     * new map, so the read is of one whole set.
     */
    @Override
    public Map<String, String> storedTags(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "s3vectors")) {
            return Map.of();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        if (!parsed.accountId().equals(store.accountId()) || !parsed.resource().startsWith(BUCKET_RESOURCE)) {
            return Map.of();
        }
        String path = parsed.resource().substring(BUCKET_RESOURCE.length());
        int segment = path.indexOf(INDEX_SEGMENT);
        String bucketName = segment < 0 ? path : path.substring(0, segment);
        Optional<VectorBucket> bucket = AccountAwareStorageBackend.readInAccount(store, parsed.accountId(),
                buildStorageKey(parsed.region(), bucketName));
        Map<String, String> tags = segment < 0
                ? bucket.filter(held -> arn.equals(held.getVectorBucketArn())).map(VectorBucket::getTags)
                        .orElse(Map.of())
                : bucket.map(held -> held.getIndexes().get(path.substring(segment + INDEX_SEGMENT.length())))
                        .filter(index -> arn.equals(index.getIndexArn())).map(VectorIndex::getTags)
                        .orElse(Map.of());
        return new LinkedHashMap<>(tags);
    }

    /**
     * The policy S3 Vectors holds on the vector bucket {@code arn} names, or on the bucket of the index it names, which
     * the bucket's policy governs too; read in the account and Region the ARN names, whichever account asks. Empty for
     * another ARN, a bucket or index S3 Vectors does not hold, or a bucket with no policy.
     */
    public Optional<String> storedBucketPolicy(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "s3vectors")) {
            return Optional.empty();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        if (!parsed.resource().startsWith(BUCKET_RESOURCE)) {
            return Optional.empty();
        }
        String path = parsed.resource().substring(BUCKET_RESOURCE.length());
        int segment = path.indexOf(INDEX_SEGMENT);
        String bucketName = segment < 0 ? path : path.substring(0, segment);
        return AccountAwareStorageBackend.readInAccount(store, parsed.accountId(),
                        buildStorageKey(parsed.region(), bucketName))
                .filter(held -> segment < 0 ? arn.equals(held.getVectorBucketArn())
                        : Optional.ofNullable(held.getIndexes().get(path.substring(segment + INDEX_SEGMENT.length())))
                                .filter(index -> arn.equals(index.getIndexArn())).isPresent())
                .filter(held -> held.getPolicy() != null)
                .map(this::policyAsKept);
    }

    /**
     * The policy of {@code bucket} as it is shown and decided, by the ids it keeps: a role or user deleted since by its
     * unique id, as the IAM User Guide says "the principal ID appears in resource-based policies".
     */
    private String policyAsKept(VectorBucket bucket) {
        return iamService == null ? bucket.getPolicy()
                : iamService.resourcePolicyAsKept(bucket.getPolicy(), bucket.getPolicyPrincipalIds());
    }

    public Map<String, String> listTagsForResource(String resourceArn, String region) {
        TaggedResource resource = taggedResource(resourceArn, region);
        synchronized (lockFor(resource.bucketName(), resource.region())) {
            VectorBucket bucket = taggedBucket(resource, resourceArn);
            return Map.copyOf(resourceTags(bucket, resource));
        }
    }

    public void tagResource(String resourceArn, Map<String, String> tags, String region) {
        validateTags(tags);
        TaggedResource resource = taggedResource(resourceArn, region);
        synchronized (lockFor(resource.bucketName(), resource.region())) {
            VectorBucket bucket = taggedBucket(resource, resourceArn);
            Map<String, String> merged = new LinkedHashMap<>(resourceTags(bucket, resource));
            merged.putAll(tags);
            validateTagCount(merged);
            setResourceTags(bucket, resource, merged);
            store.put(buildStorageKey(resource.region(), resource.bucketName()), bucket);
        }
    }

    public void untagResource(String resourceArn, List<String> tagKeys, String region) {
        if (tagKeys == null) {
            throw SmithyValidationErrors.validationException(SmithyValidationErrors.notNull("tagKeys"));
        }
        tagKeys.forEach(key -> validateTagKey(key, "tagKeys"));
        TaggedResource resource = taggedResource(resourceArn, region);
        synchronized (lockFor(resource.bucketName(), resource.region())) {
            VectorBucket bucket = taggedBucket(resource, resourceArn);
            Map<String, String> remaining = new LinkedHashMap<>(resourceTags(bucket, resource));
            tagKeys.forEach(remaining::remove);
            setResourceTags(bucket, resource, remaining);
            store.put(buildStorageKey(resource.region(), resource.bucketName()), bucket);
        }
    }

    private void validateTags(Map<String, String> tags) {
        if (tags == null) {
            throw SmithyValidationErrors.validationException(SmithyValidationErrors.notNull("tags"));
        }
        validateTagCount(tags);
        tags.forEach((key, value) -> {
            validateTagKey(key, "tags.key");
            validateTagString(value, "tags.value", 0, 256);
        });
    }

    private void validateTagCount(Map<String, String> tags) {
        String violation = SmithyValidationErrors.sizeOutOfRange("tags", tags.size(), 0, 50);
        if (violation != null) {
            throw SmithyValidationErrors.validationException(violation);
        }
    }

    private void validateTagKey(String key, String path) {
        validateTagString(key, path, 1, 128);
        if (key.regionMatches(true, 0, "aws:", 0, 4)) {
            throw SmithyValidationErrors.validationException(SmithyValidationErrors.Violations.QUOTED
                    .constraint(path, key, "Member must not start with aws:"));
        }
    }

    private void validateTagString(String value, String path, int minLength, int maxLength) {
        if (value == null) {
            throw SmithyValidationErrors.validationException(SmithyValidationErrors.notNull(path));
        }
        String violation = SmithyValidationErrors.lengthOutOfRange(path, value, minLength, maxLength);
        if (violation != null) {
            throw SmithyValidationErrors.validationException(violation);
        }
        if (!TAG_CHARACTERS.matcher(value).matches()) {
            throw SmithyValidationErrors.validationException(
                    SmithyValidationErrors.pattern(path, value, TAG_CHARACTERS.pattern()));
        }
    }

    private TaggedResource taggedResource(String resourceArn, String region) {
        AwsArnUtils.Arn arn;
        try {
            arn = AwsArnUtils.parse(resourceArn);
        } catch (IllegalArgumentException e) {
            throw new AwsException("ValidationException", "Invalid S3 Vectors resource ARN.", 400);
        }
        boolean index = arn.resource().contains(INDEX_SEGMENT);
        String[] parts = arnParts(resourceArn, index, "ValidationException");
        ResolvedBucket bucket = inRequestScope(bucketOfArn(resourceArn, parts,
                regionResolver::partitionForRegion, "ValidationException"), region);
        return new TaggedResource(bucket.region(), bucket.bucketName(), index ? parts[3] : null);
    }

    private VectorBucket taggedBucket(TaggedResource resource, String resourceArn) {
        VectorBucket bucket = getVectorBucket(resource.bucketName(), resource.region());
        String storedArn = resource.indexName() == null ? bucket.getVectorBucketArn()
                : getIndex(bucket, resource.indexName()).getIndexArn();
        if (!resourceArn.equals(storedArn)) {
            throw new AwsException("NotFoundException", resource.indexName() == null ? NO_SUCH_BUCKET : NO_SUCH_INDEX, 404);
        }
        return bucket;
    }

    private Map<String, String> resourceTags(VectorBucket bucket, TaggedResource resource) {
        Map<String, String> tags = resource.indexName() == null ? bucket.getTags()
                : getIndex(bucket, resource.indexName()).getTags();
        return tags == null ? Map.of() : tags;
    }

    private void setResourceTags(VectorBucket bucket, TaggedResource resource, Map<String, String> tags) {
        if (resource.indexName() == null) {
            bucket.setTags(new ConcurrentHashMap<>(tags));
        } else {
            getIndex(bucket, resource.indexName()).setTags(new ConcurrentHashMap<>(tags));
        }
    }

    private record TaggedResource(String region, String bucketName, String indexName) {}

    public void putVectors(String bucketName, String indexName, List<VectorData> vectors, String region) {
        synchronized (lockFor(bucketName, region)) {
            VectorBucket bucket = getVectorBucket(bucketName, region);
            VectorIndex index = getIndex(bucket, indexName);
            boolean large = index.isLargeFilterableMetadata();

            for (VectorData v : vectors) {
                if (v.getData() != null && v.getData().size() != index.getDimension()) {
                    throw new AwsException("ValidationException",
                            "Vector dimension " + v.getData().size() + " does not match index dimension " + index.getDimension(), 400);
                }
                large |= checkMetadata(index, v.getMetadata());
            }
            vectors.forEach(v -> index.getVectors().put(v.getKey(), v));
            index.setLargeFilterableMetadata(large);
            store.put(buildStorageKey(region, bucketName), bucket);
            LOG.infov("Put {0} vectors into index {1}", vectors.size(), indexName);
        }
    }

    /**
     * Refuses a vector's metadata over the limits of the index's mode, in all and of its filterable keys, measured as
     * its JSON text in UTF-8, and returns whether the filterable part is more than a {@code CLASSIC} index can take.
     */
    private static boolean checkMetadata(VectorIndex index, Map<String, Object> metadata) {
        if (metadata == null || metadata.isEmpty()) {
            return false;
        }
        Map<String, Object> filterable = filterableMetadata(index, metadata);
        boolean enhanced = ENHANCED.equals(index.getIndexMode());
        int total = enhanced ? ENHANCED_METADATA_BYTES : CLASSIC_METADATA_BYTES;
        if (jsonBytes(metadata) > total) {
            throw new AwsException("ValidationException", "Metadata must have at most " + total + " bytes per vector",
                    400);
        }
        int limit = enhanced ? ENHANCED_FILTERABLE_BYTES : CLASSIC_FILTERABLE_BYTES;
        int size = jsonBytes(filterable);
        if (size > limit) {
            throw new AwsException("ValidationException",
                    "Filterable metadata must have at most " + limit + " bytes per vector", 400);
        }
        if (enhanced && filterable.values().stream().anyMatch(S3VectorsService::hasLongString)) {
            throw new AwsException("ValidationException", "A filterable metadata string must have at most "
                    + FILTERABLE_STRING_BYTES + " bytes", 400);
        }
        return size > CLASSIC_FILTERABLE_BYTES;
    }

    private static Map<String, Object> filterableMetadata(VectorIndex index, Map<String, Object> metadata) {
        Map<String, Object> filterable = metadata == null ? new LinkedHashMap<>() : new LinkedHashMap<>(metadata);
        index.getNonFilterableMetadataKeys().forEach(filterable::remove);
        return filterable;
    }

    private static int jsonBytes(Map<String, Object> metadata) {
        return JacksonConfig.jsonMapper().writeValueAsBytes(metadata).length;
    }

    private static boolean hasLongString(Object value) {
        return value instanceof List<?> values ? values.stream().anyMatch(S3VectorsService::hasLongString)
                : value instanceof String text
                        && text.getBytes(StandardCharsets.UTF_8).length > FILTERABLE_STRING_BYTES;
    }

    public List<VectorData> getVectors(String bucketName, String indexName, List<String> keys, String region) {
        VectorIndex index = getIndex(bucketName, indexName, region);
        List<VectorData> result = new ArrayList<>();
        for (String key : keys) {
            VectorData v = index.getVectors().get(key);
            if (v != null) {
                result.add(v);
            }
        }
        return result;
    }

    /**
     * Lists the vectors stored in an index with cursor-based pagination, ordered by key.
     * The index may be identified by {@code bucketName}/{@code indexName} or by {@code indexArn} alone,
     * matching the ListVectors input contract.
     */
    public ListVectorsResult listVectors(String bucketName, String indexName, String indexArn,
                                          Integer maxResults, String nextToken, String region) {
        int limit = Pagination.validatePageSize(maxResults, 500, 1000, "ValidationException");
        VectorIndex index = resolveIndex(bucketName, indexName, indexArn, region);
        String lastKey = decodeToken(nextToken);

        List<VectorData> allVectors = index.getVectors().values().stream()
                .sorted(Comparator.comparing(VectorData::getKey))
                .collect(Collectors.toList());

        int startIndex = 0;
        if (lastKey != null) {
            for (int i = 0; i < allVectors.size(); i++) {
                if (allVectors.get(i).getKey().compareTo(lastKey) > 0) {
                    startIndex = i;
                    break;
                }
                if (i == allVectors.size() - 1) {
                    startIndex = allVectors.size();
                }
            }
        }

        List<VectorData> page = allVectors.stream()
                .skip(startIndex)
                .limit(limit)
                .collect(Collectors.toList());

        String newNextToken = null;
        if (startIndex + limit < allVectors.size() && !page.isEmpty()) {
            newNextToken = encodeToken(page.get(page.size() - 1).getKey());
        }

        return new ListVectorsResult(page, newNextToken);
    }

    /**
     * Resolves an index by name or by ARN (format: {@code <bucketArn>/index/<indexName>}), matching
     * ListVectors' "vectorBucketName + indexName, or indexArn alone" input contract.
     */
    private VectorIndex resolveIndex(String bucketName, String indexName, String indexArn, String region) {
        ResolvedIndex target = resolveIndexTarget(bucketName, indexName, indexArn, region);
        return getIndex(target.bucketName(), target.indexName(), target.region());
    }

    /**
     * The index a request names, by its {@code vectorBucketName} and {@code indexName} or by its {@code indexArn},
     * refused as S3 Vectors refuses a request that gives neither or mixes them. The ARN's bucket is checked as a bucket
     * ARN is ({@link #inRequestScope}).
     */
    public ResolvedIndex resolveIndexTarget(String bucketName, String indexName, String indexArn, String region) {
        String bucket = blankToNull(bucketName);
        String index = blankToNull(indexName);
        String arn = blankToNull(indexArn);
        boolean byArn = arn != null && bucket == null && index == null;
        boolean byName = arn == null && bucket != null && index != null;
        if (!byArn && !byName) {
            throw new AwsException("ValidationException",
                    "Must specify either indexArn or both vectorBucketName and indexName", 400);
        }
        if (byName) {
            return new ResolvedIndex(bucket, index, region);
        }
        String[] parts = arnParts(arn, true, "ValidationException");
        ResolvedBucket owner = inRequestScope(bucketOfArn(arn, parts, regionResolver::partitionForRegion,
                "ValidationException"), region);
        return new ResolvedIndex(owner.bucketName(), parts[3], owner.region());
    }

    /**
     * Encodes a pagination cursor as an opaque Base64 token over the raw key — no JSON wrapping, so
     * keys containing quotes or other JSON-significant characters round-trip correctly.
     */
    private String encodeToken(String lastKey) {
        if (lastKey == null) {
            return null;
        }
        return Base64.getEncoder().encodeToString(lastKey.getBytes(StandardCharsets.UTF_8));
    }

    private String decodeToken(String token) {
        if (token == null || token.isEmpty()) {
            return null;
        }
        try {
            return new String(Base64.getDecoder().decode(token), StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new AwsException("InvalidNextTokenException", "Invalid pagination token", 400);
        }
    }

    public record ListVectorsResult(List<VectorData> vectors, String nextToken) {}

    public void deleteVectors(String bucketName, String indexName, List<String> keys, String region) {
        synchronized (lockFor(bucketName, region)) {
            VectorBucket bucket = getVectorBucket(bucketName, region);
            VectorIndex index = getIndex(bucket, indexName);
            for (String key : keys) {
                index.getVectors().remove(key);
            }
            store.put(buildStorageKey(region, bucketName), bucket);
            LOG.infov("Deleted {0} vectors from index {1}", keys.size(), indexName);
        }
    }

    /** The page of {@code query}'s results on the index that {@code nextToken} goes on with, or the first. */
    S3VectorsQuery.Page queryVectors(String bucketName, String indexName, VectorQuery query, String nextToken,
                                     String region) {
        return S3VectorsQuery.run(getIndex(bucketName, indexName, region), query, nextToken, queryMarkers);
    }
}
