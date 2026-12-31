package io.floci.aws.services.cloudtrail;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.floci.aws.core.common.AccountResolver;
import io.floci.aws.core.common.AwsArnShapes;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsEndpoints;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.AwsRequestIds;
import io.floci.aws.core.common.IamGlobalConditionKeys;
import io.floci.aws.core.common.IamGlobalConditionKeys.ValueSource;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.cloudtrail.model.AdvancedEventSelector;
import io.floci.aws.services.cloudtrail.model.AdvancedFieldSelector;
import io.floci.aws.services.cloudtrail.model.DataResource;
import io.floci.aws.services.cloudtrail.model.EventSelector;
import io.floci.aws.services.cloudtrail.model.Trail;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.s3.S3ResourceArns;
import io.floci.core.lifecycle.Resettable;
import io.floci.core.storage.StorageBackend;
import io.quarkus.runtime.annotations.RegisterForReflection;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import static io.floci.aws.core.common.Strings.blankToNull;
import static io.floci.aws.core.common.auth.SigV4RequestValidator.LEGACY_ACCESS_KEY_ID;

@ApplicationScoped
public class CloudTrailService implements StoredResourceArns, Resettable {

    private static final Logger LOG = Logger.getLogger(CloudTrailService.class);

    private static final String EVENT_VERSION = "1.11";
    private static final String S3_EVENT_SOURCE = ServicePrincipals.of("s3");
    /** What a trail's ARN resource starts with, its name following. */
    private static final String TRAIL_RESOURCE = "trail/";
    /** The global key a session's source identity is carried as ({@link IamService.CallerArns#carriedKeys}). */
    private static final String SOURCE_IDENTITY_KEY = IamGlobalConditionKeys.key(ValueSource.SOURCE_IDENTITY);
    static final int MAX_PENDING_RECORDS_PER_TRAIL = 1024;
    static final long MAX_PENDING_BYTES_PER_TRAIL = 4L * 1024L * 1024L;

    private final StorageBackend<String, CloudTrailEntry> store;
    private final RegionResolver regionResolver;
    private final IamService iamService;
    private final ObjectMapper mapper;

    /** Per-trail pending record buffers: ephemeral, never persisted. */
    private final ConcurrentHashMap<PendingTrailKey, PendingRecordBuffer> pendingRecordsByTrail =
            new ConcurrentHashMap<>();

    /**
     * Backs {@link #withTrailLock}: serializes read-modify-write mutations to the same trail. A
     * plain {@code get} then {@code put} on the store is not atomic across the pair, so two
     * overlapping mutations of the same trail, even from different actions, e.g. AddTags racing
     * StartLogging, can interleave such that the second {@code put} replaces the whole entry the
     * first read, silently discarding whatever the first call changed.
     */
    private final ConcurrentHashMap<String, Object> trailLocks = new ConcurrentHashMap<>();

    private final CloudTrailEventHistory eventHistory = new CloudTrailEventHistory();

    @Inject
    public CloudTrailService(StorageFactory storageFactory, RegionResolver regionResolver,
                             IamService iamService, ObjectMapper mapper) {
        this.store = storageFactory.create("cloudtrail", "cloudtrail-trails.json",
                new TypeReference<Map<String, CloudTrailEntry>>() {});
        this.regionResolver = regionResolver;
        this.iamService = iamService;
        this.mapper = mapper;
    }

    // --- Control plane ---

    public Trail createTrail(String region, String name, String s3BucketName, String s3KeyPrefix,
                             String snsTopicArn, boolean includeGlobalServiceEvents,
                             boolean isMultiRegionTrail, boolean enableLogFileValidation,
                             boolean isOrganizationTrail) {
        return createTrail(region, name, s3BucketName, s3KeyPrefix, snsTopicArn,
                includeGlobalServiceEvents, isMultiRegionTrail, enableLogFileValidation,
                isOrganizationTrail, Map.of());
    }

    /**
     * Creates a trail, optionally tagged from the outset. CreateTrail carries a {@code TagsList}
     * on the wire, and the Terraform AWS provider always sends the resource's tags there rather
     * than through a follow-up AddTags, then reads them back with ListTags on every refresh, so
     * tags dropped here would surface as a perpetual diff on {@code aws_cloudtrail}.
     */
    public Trail createTrail(String region, String name, String s3BucketName, String s3KeyPrefix,
                             String snsTopicArn, boolean includeGlobalServiceEvents,
                             boolean isMultiRegionTrail, boolean enableLogFileValidation,
                             boolean isOrganizationTrail, Map<String, String> tags) {
        return createTrail(region, name, s3BucketName, s3KeyPrefix, snsTopicArn, includeGlobalServiceEvents,
                isMultiRegionTrail, enableLogFileValidation, isOrganizationTrail, tags, null, null, null);
    }

    /**
     * @param kmsKeyId                  the key the trail's log files are encrypted with, recorded and
     *                                  reported back; Floci writes the files unencrypted
     * @param cloudWatchLogsLogGroupArn the log group events are also delivered to, recorded only
     * @param cloudWatchLogsRoleArn     the role CloudTrail assumes for that delivery
     */
    public Trail createTrail(String region, String name, String s3BucketName, String s3KeyPrefix,
                             String snsTopicArn, boolean includeGlobalServiceEvents,
                             boolean isMultiRegionTrail, boolean enableLogFileValidation,
                             boolean isOrganizationTrail, Map<String, String> tags, String kmsKeyId,
                             String cloudWatchLogsLogGroupArn, String cloudWatchLogsRoleArn) {
        return createTrail(region, name, s3BucketName, s3KeyPrefix, snsTopicArn, includeGlobalServiceEvents,
                isMultiRegionTrail, enableLogFileValidation, isOrganizationTrail, tags, kmsKeyId,
                cloudWatchLogsLogGroupArn, cloudWatchLogsRoleArn, null);
    }

    /**
     * @param recursiveLogging whether the trail records CloudTrail's own log file deliveries; null for the default,
     *                         true
     */
    public Trail createTrail(String region, String name, String s3BucketName, String s3KeyPrefix,
                             String snsTopicArn, boolean includeGlobalServiceEvents,
                             boolean isMultiRegionTrail, boolean enableLogFileValidation,
                             boolean isOrganizationTrail, Map<String, String> tags, String kmsKeyId,
                             String cloudWatchLogsLogGroupArn, String cloudWatchLogsRoleArn,
                             Boolean recursiveLogging) {
        validateTrailName(name);
        validateCloudWatchLogs(cloudWatchLogsLogGroupArn, cloudWatchLogsRoleArn);
        if (s3BucketName == null || s3BucketName.isEmpty()) {
            throw new AwsException("S3BucketDoesNotExistException", "S3 bucket name is required.", 400);
        }
        Map<String, String> initialTags = tags == null ? Map.of() : tags;
        if (initialTags.size() > MAX_TAGS_PER_RESOURCE) {
            throw new AwsException("TagsLimitExceededException",
                    "Tag limit exceeded for trail " + name
                            + ". Maximum allowed: " + MAX_TAGS_PER_RESOURCE + ".", 400);
        }
        String key = regionKey(region, name);
        if (store.get(key).isPresent()) {
            throw new AwsException("TrailAlreadyExistsException",
                    "Trail " + name + " already exists.", 400);
        }
        String arn = AwsArnUtils.Arn.of("cloudtrail", region, regionResolver.getAccountId(),
                TRAIL_RESOURCE + name).toString();
        Trail trail = new Trail(
                name, arn, s3BucketName, s3KeyPrefix, snsTopicArn,
                includeGlobalServiceEvents, isMultiRegionTrail, region,
                enableLogFileValidation, false, false, isOrganizationTrail,
                blankToNull(kmsKeyId), blankToNull(cloudWatchLogsLogGroupArn), blankToNull(cloudWatchLogsRoleArn),
                recursiveLogging);
        store.put(key, new CloudTrailEntry(trail, List.of(), List.of(), false, null, null,
                initialTags, null, null));
        return trail;
    }

    /** CloudTrail needs both halves of CloudWatch Logs delivery, or neither. */
    private static void validateCloudWatchLogs(String logGroupArn, String roleArn) {
        boolean group = logGroupArn != null && !logGroupArn.isBlank();
        boolean role = roleArn != null && !roleArn.isBlank();
        if (group && !role) {
            throw new AwsException("InvalidCloudWatchLogsRoleArnException",
                    "You must specify a role ARN when you specify a CloudWatch Logs log group.", 400);
        }
        if (role && !group) {
            throw new AwsException("InvalidCloudWatchLogsLogGroupArnException",
                    "You must specify a log group ARN when you specify a CloudWatch Logs role.", 400);
        }
    }

    public void deleteTrail(String region, String trailNameOrArn) {
        Trail trail = findTrailOrThrow(region, trailNameOrArn);
        String key = regionKey(trail.homeRegion(), trail.name());
        withTrailLock(key, () -> store.delete(key));
        pendingRecordsByTrail.keySet().removeIf(k -> k.trailName().equals(trail.name())
                && k.region().equals(trail.homeRegion()) && k.accountId().equals(regionResolver.getAccountId()));
    }

    public Trail updateTrail(String region, String trailNameOrArn,
                             String s3BucketName, String s3KeyPrefix, String snsTopicArn,
                             Boolean includeGlobalServiceEvents, Boolean isMultiRegionTrail,
                             Boolean enableLogFileValidation, Boolean isOrganizationTrail) {
        return updateTrail(region, trailNameOrArn, s3BucketName, s3KeyPrefix, snsTopicArn,
                includeGlobalServiceEvents, isMultiRegionTrail, enableLogFileValidation, isOrganizationTrail,
                null, null, null);
    }

    public Trail updateTrail(String region, String trailNameOrArn,
                             String s3BucketName, String s3KeyPrefix, String snsTopicArn,
                             Boolean includeGlobalServiceEvents, Boolean isMultiRegionTrail,
                             Boolean enableLogFileValidation, Boolean isOrganizationTrail,
                             String kmsKeyId, String cloudWatchLogsLogGroupArn, String cloudWatchLogsRoleArn) {
        return updateTrail(region, trailNameOrArn, s3BucketName, s3KeyPrefix, snsTopicArn, includeGlobalServiceEvents,
                isMultiRegionTrail, enableLogFileValidation, isOrganizationTrail, kmsKeyId, cloudWatchLogsLogGroupArn,
                cloudWatchLogsRoleArn, null);
    }

    /**
     * A null KMS or CloudWatch Logs argument leaves the setting as it is; an empty one removes it,
     * as UpdateTrail does on AWS. A null {@code recursiveLogging} leaves it as it is too.
     */
    public Trail updateTrail(String region, String trailNameOrArn,
                             String s3BucketName, String s3KeyPrefix, String snsTopicArn,
                             Boolean includeGlobalServiceEvents, Boolean isMultiRegionTrail,
                             Boolean enableLogFileValidation, Boolean isOrganizationTrail,
                             String kmsKeyId, String cloudWatchLogsLogGroupArn, String cloudWatchLogsRoleArn,
                             Boolean recursiveLogging) {
        return rewriteTrail(region, trailNameOrArn, existing -> {
            Trail updated = withSettings(existing, false, s3KeyPrefix, s3BucketName, snsTopicArn,
                    includeGlobalServiceEvents, isMultiRegionTrail, enableLogFileValidation, isOrganizationTrail,
                    kmsKeyId, cloudWatchLogsLogGroupArn, cloudWatchLogsRoleArn, recursiveLogging);
            validateCloudWatchLogs(updated.cloudWatchLogsLogGroupArn(), updated.cloudWatchLogsRoleArn());
            return updated;
        });
    }

    /**
     * Writes the S3 key prefix exactly as given, null included, which {@link #updateTrail} reads as
     * "keep". Only a CloudFormation update that drops the prefix calls it.
     */
    public Trail replaceTrailS3KeyPrefix(String region, String trailNameOrArn, String s3KeyPrefix) {
        return rewriteTrail(region, trailNameOrArn, existing -> withSettings(existing, true, s3KeyPrefix,
                null, null, null, null, null, null, null, null, null, null));
    }

    /** Reads the stored trail under its lock, stores what {@code change} returns for it, and returns that. */
    private Trail rewriteTrail(String region, String trailNameOrArn, Function<Trail, Trail> change) {
        Trail resolved = findTrailOrThrow(region, trailNameOrArn);
        String key = regionKey(resolved.homeRegion(), resolved.name());
        return withTrailLock(key, () -> {
            CloudTrailEntry entry = store.get(key).orElseThrow(() -> trailNotFound(region, trailNameOrArn));
            Trail updated = change.apply(entry.trail());
            store.put(key, entry.withTrail(updated));
            return updated;
        });
    }

    /**
     * {@code existing} with each non-null setting replaced; an empty KMS or CloudWatch Logs value removes
     * that setting. {@code replacePrefix} writes {@code s3KeyPrefix} as given, null included.
     */
    private static Trail withSettings(Trail existing, boolean replacePrefix, String s3KeyPrefix,
                                      String s3BucketName, String snsTopicArn,
                                      Boolean includeGlobalServiceEvents, Boolean isMultiRegionTrail,
                                      Boolean enableLogFileValidation, Boolean isOrganizationTrail,
                                      String kmsKeyId, String cloudWatchLogsLogGroupArn,
                                      String cloudWatchLogsRoleArn, Boolean recursiveLogging) {
        return new Trail(
                existing.name(),
                existing.trailArn(),
                s3BucketName != null ? s3BucketName : existing.s3BucketName(),
                replacePrefix || s3KeyPrefix != null ? s3KeyPrefix : existing.s3KeyPrefix(),
                snsTopicArn != null ? snsTopicArn : existing.snsTopicArn(),
                includeGlobalServiceEvents != null ? includeGlobalServiceEvents : existing.includeGlobalServiceEvents(),
                isMultiRegionTrail != null ? isMultiRegionTrail : existing.isMultiRegionTrail(),
                existing.homeRegion(),
                enableLogFileValidation != null ? enableLogFileValidation : existing.logFileValidationEnabled(),
                existing.hasCustomEventSelectors(),
                existing.hasInsightSelectors(),
                isOrganizationTrail != null ? isOrganizationTrail : existing.isOrganizationTrail(),
                kmsKeyId != null ? blankToNull(kmsKeyId) : existing.kmsKeyId(),
                cloudWatchLogsLogGroupArn != null
                        ? blankToNull(cloudWatchLogsLogGroupArn) : existing.cloudWatchLogsLogGroupArn(),
                cloudWatchLogsRoleArn != null ? blankToNull(cloudWatchLogsRoleArn) : existing.cloudWatchLogsRoleArn(),
                recursiveLogging != null ? recursiveLogging : existing.recursiveLogging());
    }

    public List<Trail> describeTrails(String region, List<String> trailNameOrArnList) {
        return describeTrails(region, trailNameOrArnList, true);
    }

    /**
     * The trails {@code DescribeTrails} answers. With no names, the caller's Region's trails and,
     * when {@code includeShadowTrails} holds, the shadows of multi-Region trails created in another
     * Region; named trails are looked up as {@link #findTrail} reads them, whatever the flag.
     */
    public List<Trail> describeTrails(String region, List<String> trailNameOrArnList, boolean includeShadowTrails) {
        if (trailNameOrArnList == null || trailNameOrArnList.isEmpty()) {
            List<Trail> results = new ArrayList<>();
            for (String k : store.keys()) {
                String trailRegion = regionFromKey(k);
                CloudTrailEntry entry = store.get(k).orElse(null);
                if (entry == null) continue;
                Trail t = entry.trail();
                if (trailRegion.equals(region) || (includeShadowTrails && t.isMultiRegionTrail())) {
                    results.add(t);
                }
            }
            return results;
        }
        List<Trail> results = new ArrayList<>();
        for (String nameOrArn : trailNameOrArnList) {
            Trail t = findTrail(region, nameOrArn);
            if (t != null) results.add(t);
        }
        return results;
    }

    /**
     * The settings of the one trail {@code GetTrail} names: by name in the caller's Region, or by ARN
     * in any Region of the account. A request naming none is refused before the lookup, where a null
     * name would read the key of a trail called {@code null}.
     */
    public Trail describeTrail(String region, String trailNameOrArn) {
        if (trailNameOrArn == null || trailNameOrArn.isEmpty()) {
            throw new AwsException("InvalidTrailNameException", "Trail name is required.", 400);
        }
        return findTrailOrThrow(region, trailNameOrArn);
    }

    public List<EventSelector> putEventSelectors(String region, String trailNameOrArn, List<EventSelector> selectors) {
        Trail trail = findTrailOrThrow(region, trailNameOrArn);
        List<EventSelector> normalized = selectors == null ? List.of() : List.copyOf(selectors);
        String key = regionKey(trail.homeRegion(), trail.name());
        withTrailLock(key, () -> store.get(key).ifPresent(entry -> store.put(key, entry.withSelectors(normalized, true))));
        return normalized;
    }

    public List<EventSelector> getEventSelectors(String region, String trailNameOrArn) {
        Trail trail = findTrailOrThrow(region, trailNameOrArn);
        return store.get(regionKey(trail.homeRegion(), trail.name()))
                .map(e -> e.selectors() != null ? e.selectors() : List.<EventSelector>of())
                .orElse(List.of());
    }

    public List<AdvancedEventSelector> putAdvancedEventSelectors(
            String region, String trailNameOrArn, List<AdvancedEventSelector> selectors) {
        Trail trail = findTrailOrThrow(region, trailNameOrArn);
        List<AdvancedEventSelector> normalized = selectors == null ? List.of() : List.copyOf(selectors);
        String key = regionKey(trail.homeRegion(), trail.name());
        withTrailLock(key, () -> store.get(key).ifPresent(entry -> store.put(key, entry.withAdvancedSelectors(normalized, true))));
        return normalized;
    }

    public List<AdvancedEventSelector> getAdvancedEventSelectors(String region, String trailNameOrArn) {
        Trail trail = findTrailOrThrow(region, trailNameOrArn);
        return store.get(regionKey(trail.homeRegion(), trail.name()))
                .map(e -> e.advancedSelectors() != null ? e.advancedSelectors() : List.<AdvancedEventSelector>of())
                .orElse(List.of());
    }

    public List<TrailInfo> listTrails(String region) {
        List<TrailInfo> result = new ArrayList<>();
        for (String k : store.keys()) {
            CloudTrailEntry entry = store.get(k).orElse(null);
            if (entry == null) {
                continue;
            }
            Trail t = entry.trail();
            if (regionFromKey(k).equals(region) || t.isMultiRegionTrail()) {
                result.add(new TrailInfo(t.name(), t.trailArn(), t.homeRegion()));
            }
        }
        return result;
    }

    @RegisterForReflection
    public record TrailInfo(
            @JsonProperty("Name") String name,
            @JsonProperty("TrailARN") String trailArn,
            @JsonProperty("HomeRegion") String homeRegion) {
    }

    public void startLogging(String region, String trailNameOrArn) {
        Trail trail = findTrailOrThrow(region, trailNameOrArn);
        String key = regionKey(trail.homeRegion(), trail.name());
        withTrailLock(key, () -> store.get(key).ifPresent(entry -> store.put(key, entry.startLogging(System.currentTimeMillis()))));
    }

    public void stopLogging(String region, String trailNameOrArn) {
        Trail trail = findTrailOrThrow(region, trailNameOrArn);
        String key = regionKey(trail.homeRegion(), trail.name());
        withTrailLock(key, () -> store.get(key).ifPresent(entry -> store.put(key, entry.stopLogging(System.currentTimeMillis()))));
    }

    public TrailStatus getTrailStatus(String region, String trailNameOrArn) {
        Trail trail = findTrailOrThrow(region, trailNameOrArn);
        return store.get(regionKey(trail.homeRegion(), trail.name()))
                .map(e -> new TrailStatus(e.logging(), e.startLoggingTime(), e.stopLoggingTime(),
                        e.latestDeliveryTime(), e.latestDeliveryError()))
                .orElse(new TrailStatus(false, null, null, null, null));
    }

    // --- Tagging ---
    //
    // AddTags/RemoveTags/ListTags identify the trail solely by ARN (ResourceId /
    // ResourceIdList), unlike every other CloudTrail action here which also accepts a
    // bare trail name, so these do not take a `region` parameter.

    private static final int MAX_TAGS_PER_RESOURCE = 50;

    public void addTags(String resourceId, Map<String, String> tagsToAdd) {
        String key = findKeyByArnOrThrow(resourceId);
        withTrailLock(key, () -> {
            CloudTrailEntry entry = store.get(key).orElseThrow(() -> new AwsException(
                    "ResourceNotFoundException", "Resource not found: " + resourceId, 400));
            Map<String, String> merged = entry.mutableTags();
            merged.putAll(tagsToAdd);
            if (merged.size() > MAX_TAGS_PER_RESOURCE) {
                throw new AwsException("TagsLimitExceededException",
                        "Tag limit exceeded for resource " + resourceId
                                + ". Maximum allowed: " + MAX_TAGS_PER_RESOURCE + ".", 400);
            }
            store.put(key, entry.withTags(merged));
        });
    }

    public void removeTags(String resourceId, List<String> tagKeys) {
        String key = findKeyByArnOrThrow(resourceId);
        withTrailLock(key, () -> {
            CloudTrailEntry entry = store.get(key).orElseThrow(() -> new AwsException(
                    "ResourceNotFoundException", "Resource not found: " + resourceId, 400));
            Map<String, String> remaining = entry.mutableTags();
            tagKeys.forEach(remaining::remove);
            store.put(key, entry.withTags(remaining));
        });
    }

    public Map<String, String> listTags(String resourceId) {
        return findEntryByArnOrThrow(resourceId).tags();
    }

    @Override
    public String namespace() {
        return "cloudtrail";
    }

    /** A request names a trail by its name or its ARN, the name being the end of its ARN: nothing to find. */
    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return Optional.empty();
    }

    /**
     * The tags of the trail whose ARN is {@code arn}, in the request's account, where the tag handlers read: an ARN of
     * another account names none. Read in place under the trail's home Region, which its ARN names, and its name, a
     * trail stored before storage was account-aware included, and matched on the whole ARN. A tag CloudTrail holds
     * with no value, which AddTags allows, reads as the empty string, so a condition compares a string. A trail is
     * stored whole and its tags never change in place, so the read is of one whole set.
     */
    @Override
    public Map<String, String> storedTags(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "cloudtrail")) {
            return Map.of();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        if (!parsed.accountId().equals(regionResolver.getAccountId())
                || !parsed.resource().startsWith(TRAIL_RESOURCE)) {
            return Map.of();
        }
        Map<String, String> tags = new LinkedHashMap<>();
        AccountAwareStorageBackend.readInAccount(store, parsed.accountId(),
                        regionKey(parsed.region(), parsed.resource().substring(TRAIL_RESOURCE.length())))
                .filter(entry -> arn.equals(entry.trail().trailArn()))
                .ifPresent(entry -> entry.tags().forEach((key, value) -> tags.put(key, value == null ? "" : value)));
        return tags;
    }

    private CloudTrailEntry findEntryByArnOrThrow(String resourceId) {
        String key = findKeyByArnOrThrow(resourceId);
        return store.get(key).orElseThrow(() -> new AwsException(
                "ResourceNotFoundException", "Resource not found: " + resourceId, 400));
    }

    /** Validates {@code resourceId} as a trail ARN and resolves it to a storage key, without
     *  reading the entry itself. Callers that go on to mutate the entry must re-read it inside
     *  {@link #withTrailLock} rather than reuse a value read here. */
    private String findKeyByArnOrThrow(String resourceId) {
        AwsArnUtils.Arn arn;
        try {
            arn = AwsArnUtils.parse(resourceId);
        } catch (IllegalArgumentException e) {
            throw new AwsException("CloudTrailARNInvalidException",
                    resourceId + " is not a valid ARN.", 400);
        }
        if (!"cloudtrail".equals(arn.service()) || !arn.resource().startsWith(TRAIL_RESOURCE)) {
            throw new AwsException("CloudTrailARNInvalidException",
                    resourceId + " is not a valid trail ARN.", 400);
        }
        for (String k : store.keys()) {
            CloudTrailEntry entry = store.get(k).orElse(null);
            if (entry != null && resourceId.equals(entry.trail().trailArn())) {
                return k;
            }
        }
        throw new AwsException("ResourceNotFoundException",
                "Resource not found: " + resourceId, 400);
    }

    /**
     * Runs {@code action} with exclusive access to trail {@code key}, so overlapping mutations of
     * the same trail (even from different actions) can't interleave and clobber one another.
     * Piggybacks on {@link ConcurrentHashMap#compute}'s documented per-key atomicity as the
     * mutex, rather than a plain lock-object map: returning null from the remapping function
     * drops the bookkeeping entry the instant the call finishes, so {@code trailLocks} never
     * accumulates one entry per trail ever mutated, unlike a map of retained lock objects would.
     */
    private <T> T withTrailLock(String key, Supplier<T> action) {
        Object[] box = new Object[1];
        trailLocks.compute(key, (k, v) -> {
            box[0] = action.get();
            return null;
        });
        @SuppressWarnings("unchecked")
        T result = (T) box[0];
        return result;
    }

    private void withTrailLock(String key, Runnable action) {
        withTrailLock(key, () -> {
            action.run();
            return null;
        });
    }

    // --- Data plane: called by S3 (and other services) when an op happens ---

    /**
     * One management API call. {@code requestParameters} and {@code responseElements} may be null,
     * which the record carries as a JSON null, as CloudTrail does for a call without parameters and
     * for a read-only call or a failed one. {@code sourceIp}, {@code userAgent} and
     * {@code requestId} are left out of the record, or the request's own ID ({@link AwsRequestIds}) is recorded, the
     * one its response answers with, when null.
     * {@code globalService} marks a call to a global service such as IAM, which a trail records only
     * when it includes global service events: "Setting this value to true only delivers global service
     * events to the trail if the trail is multi-Region or if the trail's home Region is the partition
     * leader Region" (botocore's CloudTrail model, {@code IncludeGlobalServiceEvents}).
     * {@code userIdentity} is the caller as {@link #userIdentity} read it before the call ran, for a call
     * that can remove the key it was signed with; when null it is read from {@code accessKeyId} here.
     * {@code additionalEventData} and {@code resources} are left out of the record when null.
     */
    public record ManagementEventInput(String eventSource, String eventName, String region, String accessKeyId,
                                       ObjectNode requestParameters, ObjectNode responseElements,
                                       boolean readOnly, String sourceIp, String userAgent, String requestId,
                                       String errorCode, String errorMessage, boolean globalService,
                                       ObjectNode userIdentity, ObjectNode additionalEventData,
                                       ArrayNode resources) {

        /**
         * A call to a Regional service, read as its caller's when it is recorded, whose record carries no
         * {@code additionalEventData} or {@code resources}.
         */
        public ManagementEventInput(String eventSource, String eventName, String region, String accessKeyId,
                                    ObjectNode requestParameters, ObjectNode responseElements, boolean readOnly,
                                    String sourceIp, String userAgent, String requestId, String errorCode,
                                    String errorMessage) {
            this(eventSource, eventName, region, accessKeyId, requestParameters, responseElements, readOnly,
                    sourceIp, userAgent, requestId, errorCode, errorMessage, false, null, null, null);
        }

        /** A successful write, from a caller whose address and agent are not known. */
        public ManagementEventInput(String eventSource, String eventName, String region, String accessKeyId,
                                    ObjectNode requestParameters, ObjectNode responseElements) {
            this(eventSource, eventName, region, accessKeyId, requestParameters, responseElements, false,
                    null, null, null, null, null);
        }

        /**
         * This call as made by an AWS service: "For services in AWS, only the DNS name is displayed" as its
         * {@code sourceIPAddress} (the CloudTrail User Guide's record contents), and AWS records the same user agent.
         */
        public ManagementEventInput from(String servicePrincipal) {
            return new ManagementEventInput(eventSource, eventName, region, accessKeyId, requestParameters,
                    responseElements, readOnly, servicePrincipal, servicePrincipal, requestId, errorCode,
                    errorMessage, globalService, userIdentity, additionalEventData, resources);
        }
    }

    /**
     * Records one management call in the account's event history and returns the event only when
     * a logging trail also selects it.
     */
    public Optional<ObjectNode> emitManagementEvent(ManagementEventInput in) {
        return emitManagementEvent(in, Instant.now(), null, null);
    }

    /**
     * Records a call that occurred at {@code occurredAt} (epoch milliseconds), before it changed
     * the trails: a trail receives it when its logging had started before the call and had not
     * stopped before it, so a {@code StopLogging} reaches the trail it stops and a
     * {@code StartLogging} not the trail it starts. "After you turn off logging for a trail, the
     * trail can still receive events that occurred before logging was turned off"
     * (https://docs.aws.amazon.com/awscloudtrail/latest/userguide/cloudtrail-turning-off-logging.html).
     */
    public Optional<ObjectNode> emitManagementEvent(ManagementEventInput in, Long occurredAt) {
        return emitManagementEvent(in, Instant.now(), null, occurredAt);
    }

    /**
     * Records one call two accounts log, as CloudTrail logs a role assumed from another account: "That operation is
     * logged in the calling account and the account where the AWS STS operation is performed" (IAM User Guide). The
     * caller's account records {@code in}; {@code otherAccount} records it with {@code otherIdentity} as its
     * {@code userIdentity}. Both records carry the same time, request ID and {@code sharedEventID}, the "GUID
     * generated by CloudTrail to uniquely identify CloudTrail events from the same AWS action that is sent to
     * different AWS accounts" (CloudTrail record contents), each with its own {@code eventID} and
     * {@code recipientAccountId}.
     */
    public void emitManagementEvent(ManagementEventInput in, String otherAccount, ObjectNode otherIdentity) {
        Instant eventTime = Instant.now();
        String sharedEventId = UUID.randomUUID().toString();
        String requestId = in.requestId() != null ? in.requestId() : AwsRequestIds.current();
        emitManagementEvent(withIdentity(in, in.userIdentity(), requestId), eventTime, sharedEventId, null);
        RequestScopes.runAs(otherAccount, () ->
                emitManagementEvent(withIdentity(in, otherIdentity, requestId), eventTime, sharedEventId, null));
    }

    private static ManagementEventInput withIdentity(ManagementEventInput in, ObjectNode userIdentity,
                                                     String requestId) {
        return new ManagementEventInput(in.eventSource(), in.eventName(), in.region(), in.accessKeyId(),
                in.requestParameters(), in.responseElements(), in.readOnly(), in.sourceIp(), in.userAgent(), requestId,
                in.errorCode(), in.errorMessage(), in.globalService(), userIdentity, in.additionalEventData(),
                in.resources());
    }

    private Optional<ObjectNode> emitManagementEvent(ManagementEventInput in, Instant eventTime,
                                                     String sharedEventId, Long occurredAt) {
        try {
            String region = in.region() != null ? in.region() : regionResolver.getDefaultRegion();
            ObjectNode record = mapper.createObjectNode();
            record.put("eventVersion", EVENT_VERSION);
            // ISO 8601 to the second, as every record CloudTrail's guide shows ("2014-07-16T15:49:27Z").
            record.put("eventTime", DateTimeFormatter.ISO_INSTANT.format(eventTime.truncatedTo(ChronoUnit.SECONDS)));
            record.put("eventSource", in.eventSource());
            record.put("eventName", in.eventName());
            record.put("awsRegion", region);
            record.put("recipientAccountId", regionResolver.getAccountId());
            record.put("eventType", "AwsApiCall");
            record.put("eventCategory", "Management");
            record.put("managementEvent", true);
            record.put("readOnly", in.readOnly());
            record.put("eventID", UUID.randomUUID().toString());
            record.put("requestID", in.requestId() != null ? in.requestId() : AwsRequestIds.current());
            if (sharedEventId != null) {
                record.put("sharedEventID", sharedEventId);
            }
            record.set("userIdentity", in.userIdentity() != null
                    ? in.userIdentity().deepCopy() : buildUserIdentity(in.accessKeyId()));
            if (in.sourceIp() != null) {
                record.put("sourceIPAddress", in.sourceIp());
            }
            if (in.userAgent() != null) {
                record.put("userAgent", in.userAgent());
            }
            if (in.errorCode() != null) {
                record.put("errorCode", in.errorCode());
                if (in.errorMessage() != null) {
                    record.put("errorMessage", in.errorMessage());
                }
            }
            record.set("requestParameters", in.requestParameters() == null
                    ? mapper.nullNode() : in.requestParameters().deepCopy());
            record.set("responseElements", in.responseElements() == null
                    ? mapper.nullNode() : in.responseElements().deepCopy());
            if (in.additionalEventData() != null) {
                record.set("additionalEventData", in.additionalEventData().deepCopy());
            }
            if (in.resources() != null) {
                record.set("resources", in.resources().deepCopy());
            }
            eventHistory.record(regionResolver.getAccountId(), region, eventTime, record);
            Predicate<CloudTrailEntry> selects = entry -> (!in.globalService() || entry.trail().includeGlobalServiceEvents())
                    && matchesManagementEvent(entry, record);
            List<MatchedTrail> matched = occurredAt == null
                    ? trailsMatching(region, selects)
                    : trailsMatching(region, selects, occurredAt);
            if (matched.isEmpty()) {
                return Optional.empty();
            }
            for (MatchedTrail trail : matched) {
                append(new TrailKey(trail.region(), trail.trail().name(), region), record.deepCopy());
            }
            return Optional.of(record);
        } catch (RuntimeException e) {
            LOG.warnv(e, "Failed to record CloudTrail management event {0}", in.eventName());
            return Optional.empty();
        }
    }

    /**
     * The current account's management events in {@code region}, newest first, as event history
     * holds them: no trail is needed. A null attribute or bound does not filter.
     */
    public List<CloudTrailEventHistory.HistoryEvent> lookupEvents(String region,
                                                                  CloudTrailEventHistory.LookupAttribute attribute,
                                                                  Instant startTime, Instant endTime) {
        return eventHistory.lookup(regionResolver.getAccountId(), region, attribute, startTime, endTime, Instant.now());
    }

    /** Trails live in storage, which reset wipes; the event history is held here. */
    @Override
    public void clear() {
        eventHistory.clear();
    }

    /** Whether the current account has a trail, so a caller can skip building an event. */
    public boolean hasTrails() {
        return !store.isEmpty();
    }

    public void emitS3DataEvent(S3EventInput in) {
        if (store.isEmpty()) {
            return;
        }
        try {
            String region = in.region() != null ? in.region() : regionResolver.getDefaultRegion();
            List<MatchedTrail> matched = trailsMatching(region, in);
            if (matched.isEmpty()) {
                return;
            }
            ObjectNode record = buildS3Record(in, region);
            for (MatchedTrail mt : matched) {
                ObjectNode copy = record.deepCopy();
                copy.put("recipientAccountId", regionResolver.getAccountId());
                boolean accepted = append(new TrailKey(mt.region(), mt.trail().name(), region), copy);
                if (accepted) {
                    LOG.tracev("Emitted CloudTrail event {0} for trail {1}", in.eventName(), mt.trail().name());
                } else {
                    LOG.tracev("Dropped CloudTrail event {0} for trail {1}: retry buffer is full",
                            in.eventName(), mt.trail().name());
                }
            }
        } catch (Exception e) {
            // Never let emission take down an S3 op.
            LOG.warnv(e, "Failed to emit CloudTrail event for {0} {1}/{2}",
                    in.eventName(), in.bucketName(), in.key());
        }
    }

    public void requeueRecords(TrailKey key, List<ObjectNode> records) {
        if (!records.isEmpty()) {
            List<PendingRecord> pending = records.stream()
                    .map(record -> new PendingRecord(record, estimatedRecordBytes(record)))
                    .toList();
            pendingRecordsByTrail.compute(pendingTrailKey(key), (ignored, buffer) -> {
                PendingRecordBuffer updated = buffer == null ? new PendingRecordBuffer() : buffer;
                updated.requeueFront(key.eventRegion(), pending);
                return updated.isEmpty() ? null : updated;
            });
        }
    }

    public void completeDelivery(TrailKey key) {
        pendingRecordsByTrail.computeIfPresent(pendingTrailKey(key), (ignored, buffer) -> {
            buffer.completeDelivery(key.eventRegion());
            return buffer.isEmpty() ? null : buffer;
        });
    }

    public void discardPendingRecords(TrailKey key) {
        pendingRecordsByTrail.computeIfPresent(pendingTrailKey(key), (ignored, buffer) -> {
            buffer.discard(key.eventRegion());
            return buffer.isEmpty() ? null : buffer;
        });
    }

    public List<ObjectNode> drainPendingRecords(TrailKey key) {
        return drainPendingRecords(key, Integer.MAX_VALUE);
    }

    public List<ObjectNode> drainPendingRecords(TrailKey key, int maxRecords) {
        if (maxRecords <= 0) {
            return List.of();
        }
        List<ObjectNode> drained = new ArrayList<>();
        pendingRecordsByTrail.compute(pendingTrailKey(key), (ignored, buffer) -> {
            if (buffer == null) {
                return null;
            }
            drained.addAll(buffer.drain(key.eventRegion(), maxRecords));
            return buffer.isEmpty() ? null : buffer;
        });
        return drained.isEmpty() ? List.of() : drained;
    }

    public List<TrailKey> trailsWithPendingRecords() {
        List<TrailKey> result = new ArrayList<>();
        for (Map.Entry<PendingTrailKey, PendingRecordBuffer> e : pendingRecordsByTrail.entrySet()) {
            for (String eventRegion : e.getValue().eventRegions()) {
                result.add(new TrailKey(e.getKey().region(), e.getKey().trailName(), eventRegion, e.getKey().accountId()));
            }
        }
        return result;
    }

    public int pendingRecordCount(TrailKey key) {
        PendingRecordBuffer buffer = pendingRecordsByTrail.get(pendingTrailKey(key));
        return buffer == null ? 0 : buffer.pendingCount(key.eventRegion());
    }

    public Trail getTrail(String region, String trailName) {
        return store.get(regionKey(region, trailName))
                .map(CloudTrailEntry::trail)
                .orElse(null);
    }

    public void recordDeliveryFailure(TrailKey key, String error) {
        updateDeliveryStatus(key, entry -> entry.withDeliveryFailure(error));
    }

    public void recordDeliverySuccess(TrailKey key, long time) {
        updateDeliveryStatus(key, entry -> entry.withDeliverySuccess(time));
    }

    private void updateDeliveryStatus(TrailKey key, Function<CloudTrailEntry, CloudTrailEntry> update) {
        String storeKey = regionKey(key.region(), key.trailName());
        withTrailLock(storeKey, () -> store.get(storeKey).ifPresent(entry -> store.put(storeKey, update.apply(entry))));
    }

    private boolean append(TrailKey key, ObjectNode record) {
        long recordBytes = estimatedRecordBytes(record);
        boolean[] accepted = {false};
        pendingRecordsByTrail.compute(pendingTrailKey(key), (ignored, buffer) -> {
            PendingRecordBuffer updated = buffer == null ? new PendingRecordBuffer() : buffer;
            accepted[0] = updated.append(key.eventRegion(), record, recordBytes);
            return updated.isEmpty() ? null : updated;
        });
        return accepted[0];
    }

    private long estimatedRecordBytes(ObjectNode record) {
        try {
            return mapper.writeValueAsBytes(record).length;
        } catch (Exception e) {
            return record.toString().getBytes(StandardCharsets.UTF_8).length;
        }
    }

    /**
     * Identifies a pending-records queue.
     * {@code region} is the trail's home region (used for trail store lookups).
     * {@code eventRegion} is the region where the event occurred (used for the S3 delivery path).
     * For single-region trails these are the same; for multi-region trails they differ.
     * {@code accountId} preserves the owning account for background delivery.
     */
    public record TrailKey(String region, String trailName, String eventRegion, String accountId) {
        public TrailKey(String region, String trailName, String eventRegion) {
            this(region, trailName, eventRegion, null);
        }
    }

    private record PendingTrailKey(String region, String trailName, String accountId) {}

    private record PendingRecord(ObjectNode record, long byteCount) {}

    private final class PendingRecordBuffer {
        private final Map<String, ArrayDeque<PendingRecord>> recordsByRegion = new ConcurrentHashMap<>();
        private final Map<String, List<PendingRecord>> inFlightByRegion = new ConcurrentHashMap<>();
        private int recordCount;
        private long byteCount;

        synchronized boolean append(String eventRegion, ObjectNode record, long recordBytes) {
            if (!inFlightByRegion.isEmpty()
                    && (recordCount >= MAX_PENDING_RECORDS_PER_TRAIL
                    || byteCount + recordBytes > MAX_PENDING_BYTES_PER_TRAIL)) {
                return false;
            }
            recordsByRegion.computeIfAbsent(eventRegion, ignored -> new ArrayDeque<>())
                    .addLast(new PendingRecord(record, recordBytes));
            recordCount++;
            byteCount += recordBytes;
            return true;
        }

        synchronized void requeueFront(String eventRegion, List<PendingRecord> drained) {
            ArrayDeque<PendingRecord> records = recordsByRegion.computeIfAbsent(
                    eventRegion, ignored -> new ArrayDeque<>());
            boolean wasInFlight = inFlightByRegion.remove(eventRegion) != null;
            for (int i = drained.size() - 1; i >= 0; i--) {
                PendingRecord pending = drained.get(i);
                records.addFirst(pending);
                if (!wasInFlight) {
                    recordCount++;
                    byteCount += pending.byteCount();
                }
            }
            trimTailToLimit(eventRegion);
        }

        synchronized List<ObjectNode> drain(String eventRegion) {
            return drain(eventRegion, Integer.MAX_VALUE);
        }

        synchronized List<ObjectNode> drain(String eventRegion, int maxRecords) {
            ArrayDeque<PendingRecord> records = recordsByRegion.remove(eventRegion);
            if (records == null || records.isEmpty()) {
                return List.of();
            }
            List<PendingRecord> selected = new ArrayList<>(Math.min(records.size(), maxRecords));
            while (selected.size() < maxRecords && !records.isEmpty()) {
                selected.add(records.removeFirst());
            }
            if (!records.isEmpty()) {
                recordsByRegion.put(eventRegion, records);
            }
            inFlightByRegion.put(eventRegion, selected);
            List<ObjectNode> drained = new ArrayList<>(selected.size());
            for (PendingRecord pending : selected) {
                drained.add(pending.record());
            }
            return drained;
        }

        synchronized void completeDelivery(String eventRegion) {
            List<PendingRecord> inFlight = inFlightByRegion.remove(eventRegion);
            if (inFlight == null) {
                return;
            }
            for (PendingRecord pending : inFlight) {
                recordCount--;
                byteCount -= pending.byteCount();
            }
        }

        synchronized void discard(String eventRegion) {
            ArrayDeque<PendingRecord> queued = recordsByRegion.remove(eventRegion);
            if (queued != null) {
                for (PendingRecord pending : queued) {
                    recordCount--;
                    byteCount -= pending.byteCount();
                }
            }
            List<PendingRecord> inFlight = inFlightByRegion.remove(eventRegion);
            if (inFlight != null) {
                for (PendingRecord pending : inFlight) {
                    recordCount--;
                    byteCount -= pending.byteCount();
                }
            }
        }

        synchronized boolean isEmpty() {
            return recordCount == 0 && inFlightByRegion.isEmpty();
        }

        synchronized int pendingCount(String eventRegion) {
            ArrayDeque<PendingRecord> records = recordsByRegion.get(eventRegion);
            List<PendingRecord> inFlight = inFlightByRegion.get(eventRegion);
            return (records == null ? 0 : records.size()) + (inFlight == null ? 0 : inFlight.size());
        }

        synchronized List<String> eventRegions() {
            return java.util.stream.Stream.concat(recordsByRegion.keySet().stream(), inFlightByRegion.keySet().stream())
                    .distinct()
                    .filter(eventRegion -> {
                        ArrayDeque<PendingRecord> records = recordsByRegion.get(eventRegion);
                        return (records != null && !records.isEmpty()) || inFlightByRegion.containsKey(eventRegion);
                    })
                    .toList();
        }

        private void trimTailToLimit(String preferredRegion) {
            while (recordCount > MAX_PENDING_RECORDS_PER_TRAIL
                    || byteCount > MAX_PENDING_BYTES_PER_TRAIL) {
                ArrayDeque<PendingRecord> records = recordsByRegion.get(preferredRegion);
                if (records == null || records.isEmpty()) {
                    records = recordsByRegion.values().stream()
                            .filter(queue -> !queue.isEmpty())
                            .findFirst()
                            .orElseThrow();
                }
                PendingRecord dropped = records.removeLast();
                recordCount--;
                byteCount -= dropped.byteCount();
            }
        }
    }

    private PendingTrailKey pendingTrailKey(TrailKey key) {
        return new PendingTrailKey(key.region(), key.trailName(),
                key.accountId() != null ? key.accountId() : regionResolver.getAccountId());
    }

    // --- Helpers ---

    /**
     * The trails that select an S3 data event. A trail with RecursiveLogging false leaves out CloudTrail's own log file
     * deliveries: "CloudTrail filters out events where userIdentity.invokedBy is cloudtrail.amazonaws.com and the
     * eventSource and eventName match ... eventSource is s3.amazonaws.com and eventName is PutObject"
     * (https://docs.aws.amazon.com/awscloudtrail/latest/userguide/cloudtrail-trail-recursive-logging.html).
     */
    private List<MatchedTrail> trailsMatching(String region, S3EventInput in) {
        return trailsMatching(region, entry -> {
            if (in.cloudTrailDelivery() && !entry.trail().recursiveLogging()) {
                return false;
            }
            List<AdvancedEventSelector> advanced = entry.advancedSelectors();
            return advanced != null && !advanced.isEmpty()
                    ? matchesAnyAdvancedSelector(advanced, in)
                    : matchesAnySelector(entry.selectors() != null ? entry.selectors() : List.of(), in);
        });
    }

    private List<MatchedTrail> trailsMatching(String region, Predicate<CloudTrailEntry> matches) {
        return trailsMatching(region, matches, null);
    }

    /** The trails that select an event, among those logging when it occurred, or now when that is null. */
    private List<MatchedTrail> trailsMatching(String region, Predicate<CloudTrailEntry> matches, Long occurredAt) {
        List<MatchedTrail> result = new ArrayList<>();
        for (String k : store.keys()) {
            String trailRegion = regionFromKey(k);
            boolean sameRegion = trailRegion.equals(region);
            CloudTrailEntry entry = store.get(k).orElse(null);
            if (entry == null) {
                continue;
            }
            Trail trail = entry.trail();
            if (!sameRegion && !trail.isMultiRegionTrail()) {
                continue;
            }
            if (!regionResolver.partitionForRegion(region).equals(regionResolver.partitionForRegion(trail.homeRegion()))) {
                continue;
            }
            if (occurredAt == null ? !entry.logging() : !loggingWhen(entry, occurredAt)) {
                continue;
            }
            if (matches.test(entry)) {
                result.add(new MatchedTrail(trail, trailRegion));
            }
        }
        return result;
    }

    /**
     * Whether the trail records a call to CloudTrail that occurred at {@code occurredAt} (epoch milliseconds),
     * before the call changed the trail: its logging had started before the call and had not stopped before it.
     * So a {@code StopLogging} reaches the trail it stops, and a {@code StartLogging} not the trail it starts.
     */
    private static boolean loggingWhen(CloudTrailEntry entry, long occurredAt) {
        if (entry.startLoggingTime() == null || entry.startLoggingTime() >= occurredAt) {
            return false;
        }
        return entry.logging() || entry.stopLoggingTime() != null && occurredAt <= entry.stopLoggingTime();
    }

    private boolean matchesManagementEvent(CloudTrailEntry entry, ObjectNode record) {
        List<AdvancedEventSelector> advanced = entry.advancedSelectors();
        if (advanced != null && !advanced.isEmpty()) {
            return advanced.stream().anyMatch(selector -> selector.fieldSelectors() != null
                    && !selector.fieldSelectors().isEmpty()
                    && selector.fieldSelectors().stream().allMatch(field -> matchesManagementField(field, record)));
        }
        List<EventSelector> selectors = entry.selectors();
        if (selectors == null || selectors.isEmpty()) {
            return !entry.trail().hasCustomEventSelectors();
        }
        String recordType = JsonNodes.asBoolean(record.path("readOnly"), false) ? "ReadOnly" : "WriteOnly";
        return selectors.stream().anyMatch(selector -> !Boolean.FALSE.equals(selector.includeManagementEvents())
                && (selector.readWriteType() == null || "All".equalsIgnoreCase(selector.readWriteType())
                    || recordType.equalsIgnoreCase(selector.readWriteType()))
                && (selector.excludeManagementEventSources() == null
                    || !selector.excludeManagementEventSources().contains(JsonNodes.asText(record.path("eventSource")))));
    }

    private static boolean matchesManagementField(AdvancedFieldSelector field, ObjectNode record) {
        String value = switch (field.field()) {
            case "eventCategory", "eventSource", "eventName", "readOnly", "eventType" ->
                    JsonNodes.asText(record.path(field.field()));
            case "userIdentity.arn" -> JsonNodes.asText(record.path("userIdentity").path("arn"));
            default -> null;
        };
        return matchesFieldValue(field, value);
    }

    private boolean matchesAnySelector(List<EventSelector> selectors, S3EventInput in) {
        if (selectors.isEmpty()) {
            return false;
        }
        boolean isRead = isReadOnlyEvent(in.eventName());
        for (EventSelector sel : selectors) {
            String rwt = sel.readWriteType() == null ? "All" : sel.readWriteType();
            if ("ReadOnly".equalsIgnoreCase(rwt) && !isRead) continue;
            if ("WriteOnly".equalsIgnoreCase(rwt) && isRead) continue;

            List<DataResource> dataResources = sel.dataResources();
            if (dataResources == null || dataResources.isEmpty()) {
                continue;
            }
            for (DataResource dr : dataResources) {
                if (!"AWS::S3::Object".equals(dr.type())) continue;
                if (dr.values() == null) continue;
                for (String v : dr.values()) {
                    if (matchesS3DataResourceArn(v, in.bucketName(), in.key())) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private boolean matchesAnyAdvancedSelector(List<AdvancedEventSelector> selectors, S3EventInput in) {
        String arn = regionResolver.buildGlobalArn("s3", "", in.bucketName() + (in.key() != null ? "/" + in.key() : ""));
        // Bucket-level operations (e.g. ListObjects) have no object key and are reported
        // by CloudTrail as AWS::S3::Bucket resources, not AWS::S3::Object: matching real
        // AWS behavior, an AWS::S3::Object DataResource selector must never match them.
        String resourceType = in.key() != null ? "AWS::S3::Object" : "AWS::S3::Bucket";
        for (AdvancedEventSelector sel : selectors) {
            if (matchesAdvancedSelector(sel, arn, resourceType)) {
                return true;
            }
        }
        return false;
    }

    private boolean matchesAdvancedSelector(AdvancedEventSelector selector, String s3ObjectArn, String resourceType) {
        List<AdvancedFieldSelector> fieldSelectors = selector.fieldSelectors();
        if (fieldSelectors == null || fieldSelectors.isEmpty()) {
            return false;
        }
        for (AdvancedFieldSelector fs : fieldSelectors) {
            if (!matchesAdvancedFieldSelector(fs, s3ObjectArn, resourceType)) {
                return false;
            }
        }
        return true;
    }

    // Package-private for unit testing. Only the fields CloudTrail evaluates for S3 data events
    // are supported: eventCategory, resources.type, resources.ARN.
    static boolean matchesAdvancedFieldSelector(AdvancedFieldSelector fs, String s3ObjectArn, String resourceType) {
        String value = switch (fs.field()) {
            case "eventCategory" -> "Data";
            case "resources.type" -> resourceType;
            case "resources.ARN" -> s3ObjectArn;
            default -> null;
        };
        return matchesFieldValue(fs, value);
    }

    private static boolean matchesFieldValue(AdvancedFieldSelector fs, String value) {
        if (value == null) {
            return false;
        }
        if (!isEmpty(fs.equalsValues()) && fs.equalsValues().stream().noneMatch(value::equals)) {
            return false;
        }
        if (!isEmpty(fs.notEquals()) && fs.notEquals().stream().anyMatch(value::equals)) {
            return false;
        }
        if (!isEmpty(fs.startsWith()) && fs.startsWith().stream().noneMatch(value::startsWith)) {
            return false;
        }
        if (!isEmpty(fs.notStartsWith()) && fs.notStartsWith().stream().anyMatch(value::startsWith)) {
            return false;
        }
        if (!isEmpty(fs.endsWith()) && fs.endsWith().stream().noneMatch(value::endsWith)) {
            return false;
        }
        if (!isEmpty(fs.notEndsWith()) && fs.notEndsWith().stream().anyMatch(value::endsWith)) {
            return false;
        }
        return true;
    }

    private static boolean isEmpty(List<String> values) {
        return values == null || values.isEmpty();
    }

    private static final Pattern BARE_S3_ARN = Pattern.compile("arn:" + AwsArnUtils.PARTITION_REGEX + ":s3");

    // Package-private for unit testing.
    static boolean matchesS3DataResourceArn(String configured, String bucketName, String key) {
        if (configured == null) return false;
        // "arn:<partition>:s3" (bare, no ":::") is shorthand for all buckets + all objects.
        if (BARE_S3_ARN.matcher(configured).matches()) return true;
        // Forms accepted, in any partition:
        //   arn:aws:s3:::                    → all buckets, all keys
        //   arn:aws:s3:::*                   → all buckets (wildcard)
        //   arn:aws:s3:::bucket/             → all keys in bucket
        //   arn:aws:s3:::bucket/prefix       → keys with the given prefix in bucket
        //   arn:aws:s3:::*/*                 → all objects (wildcard bucket + any key)
        String tail = AwsArnUtils.resourceIfArnFor(configured, "s3").orElse(null);
        if (tail == null) return false;
        if (tail.isEmpty() || tail.equals("/")) {
            return true;
        }
        int slash = tail.indexOf('/');
        if (slash < 0) {
            return tail.equals("*") || tail.equals(bucketName);
        }
        String configBucket = tail.substring(0, slash);
        if (!configBucket.equals("*") && !configBucket.equals(bucketName)) return false;
        String configKeyPart = tail.substring(slash + 1);
        if (configKeyPart.isEmpty()) {
            return true;
        }
        if (configKeyPart.equals("*") || configKeyPart.equals("*/*")) {
            return key != null;
        }
        if (key == null) return false;
        return key.startsWith(configKeyPart);
    }

    /**
     * Whether CloudTrail records the S3 data event of the name read-only, as {@link S3DataEvents} gives it: one whose
     * operation changes nothing, so SelectObjectContent is one although it is sent as a POST. Package-private for unit
     * testing.
     */
    static boolean isReadOnlyEvent(String eventName) {
        return eventName == null || S3DataEvents.isReadOnly(eventName);
    }

    /**
     * {@code region} is the event's region, resolved by the caller. Hosts and ARNs are built from it
     * rather than from the request scope, because the log writer emits its own deliveries from the
     * flush thread, where the request region falls back to the deployment default.
     */
    private ObjectNode buildS3Record(S3EventInput in, String region) {
        String s3Host = in.bucketName() == null
                ? AwsEndpoints.s3ServiceHost(region)
                : AwsEndpoints.s3Host(in.bucketName(), region);
        String partition = AwsRegions.partitionFor(region);
        ObjectNode record = mapper.createObjectNode();
        record.put("eventVersion", EVENT_VERSION);
        record.set("userIdentity", buildUserIdentity(in.accessKeyId()));
        record.put("eventTime", DateTimeFormatter.ISO_INSTANT.format(
                Instant.ofEpochMilli((in.eventTimeMillis() == 0L
                        ? System.currentTimeMillis() : in.eventTimeMillis()))
                        .truncatedTo(java.time.temporal.ChronoUnit.SECONDS)));
        record.put("eventSource", S3_EVENT_SOURCE);
        record.put("eventName", in.eventName());
        record.put("awsRegion", region);
        record.put("sourceIPAddress", in.sourceIp() == null ? "127.0.0.1" : in.sourceIp());
        record.put("userAgent", in.userAgent() == null ? "" : in.userAgent());

        if (in.errorCode() != null) {
            record.put("errorCode", in.errorCode());
            if (in.errorMessage() != null) {
                record.put("errorMessage", in.errorMessage());
            }
        }

        ObjectNode reqParams = mapper.createObjectNode();
        if (in.bucketName() != null) reqParams.put("bucketName", in.bucketName());
        reqParams.put("Host", s3Host);
        if (in.key() != null) reqParams.put("key", in.key());
        // The bucket, host and key the request was served for stand, whatever its query names.
        in.queryParameters().forEach((name, value) -> {
            if (!reqParams.has(name)) {
                reqParams.put(name, value);
            }
        });
        if (in.requestHeaders() != null) {
            reqParams.setAll(in.requestHeaders().deepCopy());
        }
        record.set("requestParameters", reqParams);
        record.set("responseElements", in.responseElements() == null
                ? mapper.nullNode() : in.responseElements().deepCopy());

        ObjectNode addl = s3AdditionalEventData(in.bytesIn(), in.bytesOut());
        if (in.objectRetentionInfo() != null) {
            addl.set("objectRetentionInfo", in.objectRetentionInfo().deepCopy());
        }
        record.set("additionalEventData", addl);

        record.put("requestID", AwsRequestIds.s3());
        record.put("eventID", UUID.randomUUID().toString());
        record.put("readOnly", isReadOnlyEvent(in.eventName()));

        if (in.bucketName() != null) {
            ArrayNode resources = mapper.createArrayNode();
            ObjectNode bucketRes = mapper.createObjectNode();
            bucketRes.put("accountId", regionResolver.getAccountId());
            bucketRes.put("type", "AWS::S3::Bucket");
            bucketRes.put("ARN", S3ResourceArns.bucket(partition, in.bucketName()));
            resources.add(bucketRes);
            if (in.key() != null) {
                ObjectNode objRes = mapper.createObjectNode();
                objRes.put("type", "AWS::S3::Object");
                objRes.put("ARN", S3ResourceArns.object(partition, in.bucketName(), in.key()));
                resources.add(objRes);
            }
            record.set("resources", resources);
        }

        record.put("eventType", "AwsApiCall");
        record.put("managementEvent", false);
        record.put("eventCategory", "Data");

        ObjectNode tls = mapper.createObjectNode();
        tls.put("tlsVersion", "TLSv1.3");
        tls.put("cipherSuite", "TLS_AES_128_GCM_SHA256");
        tls.put("clientProvidedHostHeader", s3Host);
        record.set("tlsDetails", tls);

        return record;
    }

    /** The {@code userIdentity} a record names the caller signing with {@code accessKeyId} by, as IAM holds it now. */
    public ObjectNode userIdentity(String accessKeyId) {
        return buildUserIdentity(accessKeyId);
    }

    /** The {@code additionalEventData} S3 records carry for a request signed in its header. */
    public ObjectNode s3AdditionalEventData(long bytesIn, long bytesOut) {
        ObjectNode addl = mapper.createObjectNode();
        addl.put("SignatureVersion", "SigV4");
        addl.put("CipherSuite", "TLS_AES_128_GCM_SHA256");
        addl.put("bytesTransferredIn", bytesIn);
        addl.put("AuthenticationMethod", "AuthHeader");
        addl.put("bytesTransferredOut", bytesOut);
        return addl;
    }

    /**
     * The caller as CloudTrail's {@code userIdentity} element describes one
     * (https://docs.aws.amazon.com/awscloudtrail/latest/userguide/cloudtrail-event-reference-user-identity.html):
     * {@code Root} for the account's own credentials, with the account as {@code principalId} and no
     * {@code userName} unless the account has an alias, since "the userName field can't contain Root";
     * {@code IAMUser} for a user's key and for the credentials a user's {@code GetSessionToken}
     * issued; {@code AssumedRole} for a role session, with the role in
     * {@code sessionContext.sessionIssuer}; {@code FederatedUser} for a federation token, with the root
     * or the user that requested it as its {@code sessionIssuer}. Credentials that are temporary carry
     * a {@code sessionContext}: "If the request was made with temporary security credentials,
     * sessionContext provides information about the session created for those credentials."
     */
    private ObjectNode buildUserIdentity(String accessKeyId) {
        ObjectNode identity = mapper.createObjectNode();
        String accountId = regionResolver.getAccountId();

        if (accessKeyId == null) {
            principal(identity, "IAMUser", "AIDA" + repeat('A', 17),
                    regionResolver.buildGlobalArn("iam", accountId, "root"), accountId, "");
            identity.put("userName", "root");
            return identity;
        }
        if (LEGACY_ACCESS_KEY_ID.equals(accessKeyId) || AccountResolver.isAccountId(accessKeyId)) {
            return rootIdentity(identity, AccountResolver.isAccountId(accessKeyId) ? accessKeyId : accountId,
                    accessKeyId);
        }

        IamService.CallerArns caller = iamService.resolveCallerArns(accessKeyId).orElse(null);
        if (caller != null && caller.principalType() != null) {
            String callerAccount = AwsArnUtils.accountOrDefault(caller.callerArn(), accountId);
            IamService.SessionOrigin origin = caller.tokenIssueTime() == null
                    ? null : iamService.findSessionOrigin(accessKeyId).orElse(null);
            // The principal types are generated, so not constants a switch can name; another kind of principal is
            // described as a key Floci cannot name, below.
            String type = caller.principalType();
            if (type.equals(IamService.CallerArns.TYPE_ACCOUNT)) {
                rootIdentity(identity, callerAccount, accessKeyId);
                sessionContext(identity, caller, origin, null);
                return identity;
            }
            if (type.equals(IamService.CallerArns.TYPE_USER)) {
                principal(identity, "IAMUser", caller.userId(), caller.callerArn(), callerAccount,
                        accessKeyId);
                identity.put("userName", caller.userName());
                sessionContext(identity, caller, origin, null);
                return identity;
            }
            if (type.equals(IamService.CallerArns.TYPE_ASSUMED_ROLE)) {
                principal(identity, "AssumedRole", caller.userId(), caller.callerArn(), callerAccount,
                        accessKeyId);
                ObjectNode issuer = mapper.createObjectNode();
                issuer.put("type", "Role");
                String userId = caller.userId() == null ? "" : caller.userId();
                issuer.put("principalId", userId.contains(":") ? userId.substring(0, userId.indexOf(':')) : userId);
                issuer.put("arn", caller.principalArn());
                issuer.put("accountId", AwsArnUtils.accountOrDefault(caller.principalArn(), callerAccount));
                issuer.put("userName", AwsArnUtils.parse(caller.principalArn()).resourceId());
                ObjectNode sessionContext = sessionContext(identity, caller, origin, issuer);
                if (sessionContext != null && origin != null && origin.webIdentityProvider() != null) {
                    ObjectNode federation = sessionContext.putObject("webIdFederationData");
                    federation.put("federatedProvider", origin.webIdentityProvider());
                    federation.putObject("attributes");
                }
                return identity;
            }
            if (type.equals(IamService.CallerArns.TYPE_FEDERATED_USER)) {
                principal(identity, "FederatedUser", caller.userId(), caller.callerArn(), callerAccount,
                        accessKeyId);
                sessionContext(identity, caller, origin, origin == null ? null : federationIssuer(origin));
                return identity;
            }
        }

        principal(identity, "IAMUser", "AIDA" + repeat('A', 17),
                regionResolver.buildGlobalArn("iam", accountId, "user/anonymous"), accountId, accessKeyId);
        identity.put("userName", "anonymous");
        return identity;
    }

    /** The fields every {@code userIdentity} type carries, in the order CloudTrail writes them. */
    private static void principal(ObjectNode identity, String type, String principalId, String arn,
                                  String accountId, String accessKeyId) {
        identity.put("type", type);
        identity.put("principalId", principalId);
        identity.put("arn", arn);
        identity.put("accountId", accountId);
        identity.put("accessKeyId", accessKeyId);
    }

    /**
     * The account's root. "If the userIdentity type is Root, and you set an alias for your account,
     * the userName field contains your account alias"; without one there is no {@code userName}.
     */
    private ObjectNode rootIdentity(ObjectNode identity, String accountId, String accessKeyId) {
        principal(identity, "Root", accountId, regionResolver.buildGlobalArn("iam", accountId, "root"),
                accountId, accessKeyId);
        accountAlias(accountId).ifPresent(alias -> identity.put("userName", alias));
        return identity;
    }

    /** The alias of {@code accountId}, which IAM holds for the account a request is made in. */
    private Optional<String> accountAlias(String accountId) {
        return accountId.equals(regionResolver.getAccountId()) ? iamService.getAccountAlias() : Optional.empty();
    }

    /**
     * The {@code sessionIssuer} of a federation token: "If they obtained credentials with root or IAM
     * user credentials to call AWS STS GetFederationToken, the element provides information about the
     * root account or IAM user", whose {@code userName} is the user's name, or the root's account
     * alias where it has one.
     */
    private ObjectNode federationIssuer(IamService.SessionOrigin origin) {
        if (origin.issuerArn() == null) {
            return null;
        }
        String issuerAccount = AwsArnUtils.accountOrDefault(origin.issuerArn(), regionResolver.getAccountId());
        AwsArnUtils.Arn issuerArn = AwsArnUtils.parse(origin.issuerArn());
        boolean root = AwsArnShapes.isAccountRoot(issuerArn);
        ObjectNode issuer = mapper.createObjectNode();
        issuer.put("type", root ? "Root" : "IAMUser");
        if (origin.issuerId() != null) {
            issuer.put("principalId", origin.issuerId());
        }
        issuer.put("arn", origin.issuerArn());
        issuer.put("accountId", issuerAccount);
        if (root) {
            accountAlias(issuerAccount).ifPresent(alias -> issuer.put("userName", alias));
        } else {
            issuer.put("userName", issuerArn.resourceId());
        }
        return issuer;
    }

    /**
     * The {@code sessionContext} of a caller signing with temporary credentials, and nothing for one
     * signing with a long-term key: the {@code sessionIssuer} when there is one, the session's
     * {@code attributes}, and the source identity it was minted with, which "in service API events
     * ... is found in the sessionContext block". {@code mfaAuthenticated} is "true if the root user or
     * IAM user who used their credentials for the request also authenticated with an MFA device;
     * otherwise, false", which a role session assumed with MFA is too: "If the IAM user assumes an IAM
     * role, CloudTrail will also log mfaAuthenticated: true in the sessionContext attributes for
     * actions performed using the assumed role"
     * (https://docs.aws.amazon.com/IAM/latest/UserGuide/id_credentials_mfa_configure-api-require.html).
     * An instance's role credentials name the metadata service version that delivered them in
     * {@code ec2RoleDelivery}: "The value is 1.0 if the credentials were provided by Amazon EC2
     * Instance Metadata Service Version 1 (IMDSv1). The value is 2.0 if the credentials were provided
     * using the new IMDS scheme."
     */
    private ObjectNode sessionContext(ObjectNode identity, IamService.CallerArns caller,
                                      IamService.SessionOrigin origin, ObjectNode issuer) {
        if (caller.tokenIssueTime() == null && issuer == null) {
            return null;
        }
        ObjectNode sessionContext = identity.putObject("sessionContext");
        if (issuer != null) {
            sessionContext.set("sessionIssuer", issuer);
        }
        ObjectNode attributes = sessionContext.putObject("attributes");
        if (caller.tokenIssueTime() != null) {
            attributes.put("creationDate", DateTimeFormatter.ISO_INSTANT.format(
                    caller.tokenIssueTime().truncatedTo(ChronoUnit.SECONDS)));
        }
        attributes.put("mfaAuthenticated", String.valueOf(caller.sessionMfa() != null && caller.sessionMfa().present()
                || origin != null && origin.assumedWithMfa()));
        String sourceIdentity = caller.carriedKeys().get(SOURCE_IDENTITY_KEY);
        if (sourceIdentity != null) {
            sessionContext.put("sourceIdentity", sourceIdentity);
        }
        if (origin != null && origin.ec2RoleDelivery() != null) {
            sessionContext.put("ec2RoleDelivery", origin.ec2RoleDelivery());
        }
        return sessionContext;
    }

    private static String repeat(char c, int n) {
        char[] arr = new char[n];
        java.util.Arrays.fill(arr, c);
        return new String(arr);
    }

    private Trail findTrail(String region, String nameOrArn) {
        // ARN → cross-region scan is valid (callers use ARN to target another Region)
        if (AwsArnUtils.looksLikeArn(nameOrArn)) {
            for (String k : store.keys()) {
                CloudTrailEntry entry = store.get(k).orElse(null);
                if (entry == null) continue;
                if (nameOrArn.equals(entry.trail().trailArn())) {
                    return entry.trail();
                }
            }
            return null;
        }
        // Name → region-scoped only (AWS resolves a name only in the current Region)
        return store.get(regionKey(region, nameOrArn))
                .map(CloudTrailEntry::trail)
                .orElse(null);
    }

    /**
     * CloudTrail names the trail by its ARN and the caller by its account: "Unknown trail:
     * arn:aws:cloudtrail:us-east-1:111122223333:trail/myTrail2 for the user: 111122223333"
     * (https://docs.aws.amazon.com/awscloudtrail/latest/userguide/cloudtrail-log-file-examples.html).
     */
    private AwsException trailNotFound(String region, String nameOrArn) {
        return new AwsException("TrailNotFoundException", "Unknown trail: " + trailArn(region, nameOrArn)
                + " for the user: " + regionResolver.getAccountId(), 400);
    }

    /** The ARN of the trail {@code nameOrArn} names: itself when it is one, else the caller's trail of that name. */
    String trailArn(String region, String nameOrArn) {
        return AwsArnUtils.isArn(nameOrArn) ? nameOrArn
                : AwsArnUtils.Arn.of("cloudtrail", region, regionResolver.getAccountId(), TRAIL_RESOURCE + nameOrArn)
                        .toString();
    }

    private Trail findTrailOrThrow(String region, String nameOrArn) {
        Trail t = findTrail(region, nameOrArn);
        if (t == null) {
            throw trailNotFound(region, nameOrArn);
        }
        return t;
    }

    private static void validateTrailName(String name) {
        if (name == null || name.isEmpty()) {
            throw new AwsException("InvalidTrailNameException", "Trail name is required.", 400);
        }
        if (name.length() < 3) {
            throw new AwsException("InvalidTrailNameException",
                    "Trail name too short. Minimum allowed length: 3 characters.", 400);
        }
        if (name.length() > 128) {
            throw new AwsException("InvalidTrailNameException",
                    "Trail name too long. Maximum allowed length: 128 characters.", 400);
        }
        if (!Character.isLetterOrDigit(name.charAt(0))) {
            throw new AwsException("InvalidTrailNameException",
                    "Trail name must starts with a letter or number.", 400);
        }
        if (!Character.isLetterOrDigit(name.charAt(name.length() - 1))) {
            throw new AwsException("InvalidTrailNameException",
                    "Trail name must end with a letter or number.", 400);
        }
        for (char c : name.toCharArray()) {
            if (!Character.isLetterOrDigit(c) && c != '.' && c != '_' && c != '-') {
                throw new AwsException("InvalidTrailNameException",
                        "Trail name must only contain letters, numbers, periods, underscores, and hyphens.", 400);
            }
        }
    }

    private static String regionKey(String region, String name) {
        return region + ":" + name;
    }

    private static String regionFromKey(String key) {
        int colon = key.indexOf(':');
        return colon < 0 ? key : key.substring(0, colon);
    }

    public record TrailStatus(boolean logging, Long startLoggingTime, Long stopLoggingTime,
                              Long latestDeliveryTime, String latestDeliveryError) {
        public TrailStatus(boolean logging, Long startLoggingTime, Long stopLoggingTime) {
            this(logging, startLoggingTime, stopLoggingTime, null, null);
        }
    }

    private record MatchedTrail(Trail trail, String region) {}

    /** Input describing a single S3 op for emission. Use the builder for clarity. */
    public record S3EventInput(
            String region,
            String eventName,
            String bucketName,
            String key,
            String accessKeyId,
            String sourceIp,
            String userAgent,
            long bytesIn,
            long bytesOut,
            String errorCode,
            String errorMessage,
            long eventTimeMillis,
            Map<String, String> queryParameters,
            ObjectNode requestHeaders,
            ObjectNode objectRetentionInfo,
            ObjectNode responseElements,
            boolean cloudTrailDelivery) {

        public S3EventInput {
            queryParameters = queryParameters == null ? Map.of() : Map.copyOf(queryParameters);
        }

        public static Builder builder() { return new Builder(); }

        public static final class Builder {
            private String region;
            private String eventName;
            private String bucketName;
            private String key;
            private String accessKeyId;
            private String sourceIp;
            private String userAgent;
            private long bytesIn;
            private long bytesOut;
            private String errorCode;
            private String errorMessage;
            private long eventTimeMillis;
            private Map<String, String> queryParameters;
            private ObjectNode requestHeaders;
            private ObjectNode objectRetentionInfo;
            private ObjectNode responseElements;
            private boolean cloudTrailDelivery;

            public Builder region(String v) { this.region = v; return this; }
            public Builder eventName(String v) { this.eventName = v; return this; }
            public Builder bucketName(String v) { this.bucketName = v; return this; }
            public Builder key(String v) { this.key = v; return this; }
            public Builder accessKeyId(String v) { this.accessKeyId = v; return this; }
            public Builder sourceIp(String v) { this.sourceIp = v; return this; }
            public Builder userAgent(String v) { this.userAgent = v; return this; }
            public Builder bytesIn(long v) { this.bytesIn = v; return this; }
            public Builder bytesOut(long v) { this.bytesOut = v; return this; }
            public Builder errorCode(String v) { this.errorCode = v; return this; }
            public Builder errorMessage(String v) { this.errorMessage = v; return this; }
            public Builder eventTimeMillis(long v) { this.eventTimeMillis = v; return this; }
            /** The request's query parameters, which {@code requestParameters} carries, a sub-resource with an empty value. */
            public Builder queryParameters(Map<String, String> v) { this.queryParameters = v; return this; }
            /** The request headers {@code requestParameters} carries beside the query parameters; null for none. */
            public Builder requestHeaders(ObjectNode v) { this.requestHeaders = v; return this; }
            /** The retention and legal hold an Object Lock call left, carried in {@code additionalEventData}. */
            public Builder objectRetentionInfo(ObjectNode v) { this.objectRetentionInfo = v; return this; }
            /** What S3 answered that the record carries in {@code responseElements}; null for none. */
            public Builder responseElements(ObjectNode v) { this.responseElements = v; return this; }
            /** Whether CloudTrail itself made the call, delivering a log file, which RecursiveLogging decides on. */
            public Builder cloudTrailDelivery(boolean v) { this.cloudTrailDelivery = v; return this; }

            public S3EventInput build() {
                return new S3EventInput(region, eventName, bucketName, key, accessKeyId,
                        sourceIp, userAgent, bytesIn, bytesOut,
                        errorCode, errorMessage, eventTimeMillis, queryParameters, requestHeaders,
                        objectRetentionInfo, responseElements, cloudTrailDelivery);
            }
        }
    }
}
