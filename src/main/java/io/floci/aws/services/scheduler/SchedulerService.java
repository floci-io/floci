package io.floci.aws.services.scheduler;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.scheduler.model.EventBridgePutEventsV2Parameters;
import io.floci.aws.services.scheduler.model.KinesisParameters;
import io.floci.aws.services.scheduler.model.Schedule;
import io.floci.aws.services.scheduler.model.ScheduleGroup;
import io.floci.aws.services.scheduler.model.ScheduleRequest;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.time.Clock;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import java.util.regex.Pattern;

@ApplicationScoped
public class SchedulerService implements StoredResourceArns {

    private static final Logger LOG = Logger.getLogger(SchedulerService.class);

    // AWS EventBridge Scheduler name constraints: [0-9a-zA-Z-_.]+, 1-64 chars.
    private static final Pattern NAME_PATTERN = Pattern.compile("[0-9a-zA-Z\\-_.]{1,64}");
    private static final Pattern ROLE_ARN_PATTERN = Pattern.compile(
            "arn:(?:" + AwsArnUtils.PARTITION_REGEX + "):iam::\\d{12}:role/[\\w+=,.@/-]+");
    private static final String ROLE_ARN_MODEL_PATTERN = "^arn:aws(-[a-z]+)?:iam::\\d{12}:role\\/[\\w+=,.@\\/-]+$"; // partition-literal: the Scheduler model's RoleArn pattern, quoted verbatim in the error message
    static final String DEFAULT_GROUP = "default";
    private static final String GROUP_RESOURCE = "schedule-group/";
    // ListScheduleGroups and ListSchedules model MaxResults as 1-100 and NextToken as 1-2048 chars.
    private static final int MAX_PAGE_SIZE = 100;
    private static final int MAX_TOKEN_LENGTH = 2048;

    private final StorageBackend<String, ScheduleGroup> groupStore;
    private final StorageBackend<String, Schedule> scheduleStore;
    private final RegionResolver regionResolver;
    private final Clock clock;
    private final Function<Schedule, Optional<String>> assumeRefusal;

    @Inject
    public SchedulerService(StorageFactory storageFactory, RegionResolver regionResolver,
                            SchedulerExecutionRole executionRole) {
        this(
                storageFactory.create("scheduler", "scheduler-groups.json",
                        new TypeReference<Map<String, ScheduleGroup>>() {}),
                storageFactory.create("scheduler", "scheduler-schedules.json",
                        new TypeReference<Map<String, Schedule>>() {}),
                regionResolver,
                Clock.systemUTC(),
                executionRole::assumeRefusal
        );
    }

    SchedulerService(StorageBackend<String, ScheduleGroup> groupStore,
                     StorageBackend<String, Schedule> scheduleStore,
                     RegionResolver regionResolver) {
        this(groupStore, scheduleStore, regionResolver, Clock.systemUTC());
    }

    SchedulerService(StorageBackend<String, ScheduleGroup> groupStore,
                     StorageBackend<String, Schedule> scheduleStore,
                     RegionResolver regionResolver,
                     Clock clock) {
        this(groupStore, scheduleStore, regionResolver, clock, schedule -> Optional.empty());
    }

    SchedulerService(StorageBackend<String, ScheduleGroup> groupStore,
                     StorageBackend<String, Schedule> scheduleStore,
                     RegionResolver regionResolver,
                     Clock clock,
                     Function<Schedule, Optional<String>> assumeRefusal) {
        this.clock = clock;
        this.groupStore = groupStore;
        this.scheduleStore = scheduleStore;
        this.regionResolver = regionResolver;
        this.assumeRefusal = assumeRefusal;
    }

    // ──────────────────────────── IAM lookups ────────────────────────────

    @Override
    public String namespace() {
        return "scheduler";
    }

    /** Scheduler mints no part of an ARN a request names, so there is nothing to look up by name. */
    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return Optional.empty();
    }

    /**
     * The schedule group Scheduler acts on for a request naming none, {@code default}, which every account has in
     * every Region. Reads only: the group is not stored until a request uses it.
     */
    @Override
    public Optional<String> findDefault(String type, String region) {
        return "schedule-group".equals(type) ? Optional.of(buildGroupArn(region, DEFAULT_GROUP)) : Optional.empty();
    }

    /**
     * The tags of the schedule group stored under {@code arn}, in the account and Region the ARN names, by key, which
     * IAM gives a resource-tag condition; empty when there is none, the default group before a request stores it among
     * them. Reads that one group's entry, a pre-multi-account one of the default account in place, and matches it on
     * the whole ARN, leaving it as it is.
     */
    @Override
    public Map<String, String> storedTags(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "scheduler")) {
            return Map.of();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        if (!parsed.resource().startsWith(GROUP_RESOURCE)) {
            return Map.of();
        }
        String key = groupKey(parsed.region(), parsed.resource().substring(GROUP_RESOURCE.length()));
        String account = parsed.accountId();
        Optional<ScheduleGroup> group = groupStore instanceof AccountAwareStorageBackend<ScheduleGroup> aware
                ? aware.getForAccount(account, key).or(() -> aware.getLegacyForAccount(account, key))
                : groupStore.get(key);
        return group.filter(stored -> arn.equals(stored.getArn()))
                .<Map<String, String>>map(stored -> Map.copyOf(stored.getTags()))
                .orElse(Map.of());
    }

    // ──────────────────────────── Schedule Groups ────────────────────────────

    public ScheduleGroup getOrCreateDefaultGroup(String region) {
        String key = groupKey(region, DEFAULT_GROUP);
        return groupStore.get(key).orElseGet(() -> {
            Instant now = clock.instant();
            ScheduleGroup group = new ScheduleGroup(
                    DEFAULT_GROUP,
                    buildGroupArn(region, DEFAULT_GROUP),
                    "ACTIVE",
                    now,
                    now
            );
            groupStore.put(key, group);
            return group;
        });
    }

    public ScheduleGroup createScheduleGroup(String name, Map<String, String> tags, String region) {
        validateName(name);
        if (DEFAULT_GROUP.equals(name)) {
            throw defaultGroupIsFixed();
        }
        String key = groupKey(region, name);
        if (groupStore.get(key).isPresent()) {
            throw new AwsException("ConflictException", "Schedule group " + name + " already exists.", 409);
        }
        Instant now = clock.instant();
        ScheduleGroup group = new ScheduleGroup(
                name,
                buildGroupArn(region, name),
                "ACTIVE",
                now,
                now
        );
        if (tags != null) {
            group.getTags().putAll(tags);
        }
        groupStore.put(key, group);
        LOG.infov("Created schedule group: {0} in region {1}", name, region);
        return group;
    }

    public ScheduleGroup getScheduleGroup(String name, String region) {
        String effectiveName = (name == null || name.isBlank()) ? DEFAULT_GROUP : name;
        if (DEFAULT_GROUP.equals(effectiveName)) {
            return getOrCreateDefaultGroup(region);
        }
        validateName(effectiveName);
        return groupStore.get(groupKey(region, effectiveName))
                .orElseThrow(() -> groupNotFound(effectiveName));
    }

    /** Synchronized with {@link #recordFire}, so a fire recorded during the cascade cannot restore a schedule. */
    public synchronized void deleteScheduleGroup(String name, String region) {
        validateName(name);
        if (DEFAULT_GROUP.equals(name)) {
            throw defaultGroupIsFixed();
        }
        String key = groupKey(region, name);
        groupStore.get(key).orElseThrow(() -> groupNotFound(name));

        // Cascade-delete all schedules in this group (matches AWS behavior)
        String schedulePrefix = "schedule:" + region + ":" + name + ":";
        List<String> orphanKeys = scheduleStore.scan(k -> k.startsWith(schedulePrefix))
                .stream()
                .map(s -> scheduleKey(region, name, s.getName()))
                .toList();
        orphanKeys.forEach(scheduleStore::delete);

        groupStore.delete(key);
        LOG.infov("Deleted schedule group: {0} (removed {1} schedules)", name, orphanKeys.size());
    }

    public Map<String, String> getScheduleGroupTags(String name, String region) {
        ScheduleGroup group = getScheduleGroup(name, region);
        return Map.copyOf(group.getTags());
    }

    public void tagScheduleGroup(String name, String region, Map<String, String> tags) {
        if (tags == null || tags.isEmpty()) {
            return;
        }
        ScheduleGroup group = getScheduleGroup(name, region);
        // A new map in place of the old, never a change to the one a tag lookup may be copying (storedTags, the tag
        // listing), so each reads one whole set; writers of the group take turns.
        synchronized (group) {
            Map<String, String> updated = new HashMap<>(group.getTags());
            updated.putAll(tags);
            group.setTags(updated);
            group.setLastModificationDate(clock.instant());
        }
        groupStore.put(groupKey(region, group.getName()), group);
    }

    public void untagScheduleGroup(String name, String region, List<String> tagKeys) {
        if (tagKeys == null || tagKeys.isEmpty()) {
            return;
        }
        ScheduleGroup group = getScheduleGroup(name, region);
        synchronized (group) {
            Map<String, String> updated = new HashMap<>(group.getTags());
            tagKeys.forEach(updated::remove);
            group.setTags(updated);
            group.setLastModificationDate(clock.instant());
        }
        groupStore.put(groupKey(region, group.getName()), group);
    }

    public List<ScheduleGroup> listScheduleGroups(String namePrefix, String region) {
        getOrCreateDefaultGroup(region);
        String storagePrefix = "group:" + region + ":";
        return groupStore.scan(k -> {
            if (!k.startsWith(storagePrefix)) {
                return false;
            }
            if (namePrefix == null || namePrefix.isBlank()) {
                return true;
            }
            String groupName = k.substring(storagePrefix.length());
            return groupName.startsWith(namePrefix);
        });
    }

    public PaginatedResult<ScheduleGroup> listScheduleGroups(String namePrefix, Integer maxResults,
                                                             String nextToken, String region) {
        return Pagination.paginate(listScheduleGroups(namePrefix, region), ScheduleGroup::getName,
                maxResults, nextToken, MAX_PAGE_SIZE, MAX_PAGE_SIZE, MAX_TOKEN_LENGTH,
                "ValidationException", pageNamespace("ListScheduleGroups", region), true);
    }

    // ──────────────────────────── Schedules ────────────────────────────

    public synchronized Schedule createSchedule(ScheduleRequest req, String region) {
        validateName(req.getName());
        String effectiveGroup = resolveAndValidateGroup(req.getGroupName());
        validateScheduleRequest(req, region);
        getScheduleGroup(effectiveGroup, region); // verify group exists
        validateExpression(req);

        Schedule schedule = new Schedule();
        schedule.setName(req.getName());
        schedule.setArn(buildScheduleArn(region, effectiveGroup, req.getName()));
        schedule.setGroupName(effectiveGroup);
        schedule.setState(req.getState() != null ? req.getState() : "ENABLED");
        schedule.setScheduleExpression(req.getScheduleExpression());
        schedule.setScheduleExpressionTimezone(req.getScheduleExpressionTimezone());
        schedule.setFlexibleTimeWindow(req.getFlexibleTimeWindow());
        schedule.setTarget(req.getTarget());
        schedule.setDescription(req.getDescription());
        schedule.setActionAfterCompletion(req.getActionAfterCompletion());
        schedule.setStartDate(req.getStartDate());
        schedule.setEndDate(req.getEndDate());
        schedule.setKmsKeyArn(req.getKmsKeyArn());
        schedule.setAccountId(regionResolver.getAccountId());
        requireRoleSchedulerCanAssume(schedule);

        String key = scheduleKey(region, effectiveGroup, req.getName());
        if (scheduleStore.get(key).isPresent()) {
            throw new AwsException("ConflictException", "Schedule " + req.getName() + " already exists.", 409);
        }

        Instant now = clock.instant();
        schedule.setCreationDate(now);
        schedule.setLastModificationDate(now);
        scheduleStore.put(key, schedule);
        LOG.infov("Created schedule: {0} in group {1}, region {2}", req.getName(), effectiveGroup, region);
        return schedule;
    }

    public Schedule getSchedule(String name, String groupName, String region) {
        validateName(name);
        return requireSchedule(name, resolveAndValidateGroup(groupName), region);
    }

    public synchronized Schedule updateSchedule(ScheduleRequest req, String region) {
        validateName(req.getName());
        String effectiveGroup = resolveAndValidateGroup(req.getGroupName());
        validateScheduleRequest(req, region);
        Schedule existing = requireSchedule(req.getName(), effectiveGroup, region);
        validateExpression(req);

        Instant now = clock.instant();
        Schedule updated = new Schedule();
        updated.setName(req.getName());
        updated.setArn(existing.getArn());
        updated.setAccountId(existing.getAccountId());
        updated.setGroupName(effectiveGroup);
        updated.setState(req.getState() != null ? req.getState() : "ENABLED");
        updated.setScheduleExpression(req.getScheduleExpression());
        updated.setScheduleExpressionTimezone(req.getScheduleExpressionTimezone());
        updated.setFlexibleTimeWindow(req.getFlexibleTimeWindow());
        updated.setTarget(req.getTarget());
        updated.setDescription(req.getDescription());
        updated.setActionAfterCompletion(req.getActionAfterCompletion());
        updated.setStartDate(req.getStartDate());
        updated.setEndDate(req.getEndDate());
        updated.setKmsKeyArn(req.getKmsKeyArn());
        updated.setCreationDate(existing.getCreationDate());
        updated.setLastModificationDate(now);
        updated.setLastFiredAt(existing.getLastFiredAt());

        // AWS checks the role of an update only when the update names another one.
        if (existing.getTarget() == null
                || !Objects.equals(existing.getTarget().getRoleArn(), updated.getTarget().getRoleArn())) {
            requireRoleSchedulerCanAssume(updated);
        }
        scheduleStore.put(scheduleKey(region, effectiveGroup, req.getName()), updated);
        LOG.infov("Updated schedule: {0} in group {1}", req.getName(), effectiveGroup);
        return updated;
    }

    public synchronized void deleteSchedule(String name, String groupName, String region) {
        validateName(name);
        String effectiveGroup = resolveAndValidateGroup(groupName);
        requireSchedule(name, effectiveGroup, region);
        scheduleStore.delete(scheduleKey(region, effectiveGroup, name));
        LOG.infov("Deleted schedule: {0} in group {1}", name, effectiveGroup);
    }

    /**
     * Return every persisted schedule across all regions, groups, and accounts.
     * Used by {@link ScheduleDispatcher} to evaluate due schedules; other callers
     * should prefer {@link #listSchedules}.
     */
    public List<Schedule> listAllSchedules() {
        if (scheduleStore instanceof AccountAwareStorageBackend<Schedule> aware) {
            return aware.scanAllAccounts();
        }
        return scheduleStore.scan(k -> k.startsWith("schedule:"));
    }

    /**
     * Records in the stored schedule that the dispatcher fired it at {@code firedAt}. Synchronized
     * with update and delete, so it never writes back a stale copy over an update, and a schedule
     * deleted meanwhile, or deleted and created again under the same name, is left as it is.
     */
    public synchronized void recordFire(Schedule schedule, String region, Instant firedAt) {
        String key = scheduleKey(region, schedule.getGroupName(), schedule.getName());
        AccountAwareStorageBackend.getInAccount(scheduleStore, schedule.getAccountId(), key)
                .filter(stored -> Objects.equals(stored.getArn(), schedule.getArn())
                        && Objects.equals(stored.getCreationDate(), schedule.getCreationDate()))
                .ifPresent(stored -> {
                    stored.setLastFiredAt(firedAt);
                    AccountAwareStorageBackend.putInAccount(scheduleStore, schedule.getAccountId(), key, stored);
                });
    }

    public synchronized void deleteScheduleForAccount(String accountId, String name, String groupName,
                                                      String region) {
        String effectiveGroup = resolveAndValidateGroup(groupName);
        String key = scheduleKey(region, effectiveGroup, name);
        if (scheduleStore instanceof AccountAwareStorageBackend<Schedule> aware) {
            aware.deleteForAccount(accountId, key);
        } else {
            scheduleStore.delete(key);
        }
        LOG.infov("Deleted schedule: {0} in group {1}", name, effectiveGroup);
    }

    public List<Schedule> listSchedules(String groupName, String namePrefix, String state, String region) {
        String storagePrefix;
        if (groupName != null && !groupName.isBlank()) {
            validateName(groupName);
            storagePrefix = "schedule:" + region + ":" + groupName + ":";
        } else {
            storagePrefix = "schedule:" + region + ":";
        }
        return scheduleStore.scan(k -> {
            if (!k.startsWith(storagePrefix)) {
                return false;
            }
            // Extract schedule name (last segment after the last colon)
            String scheduleName = k.substring(k.lastIndexOf(':') + 1);
            if (namePrefix != null && !namePrefix.isBlank() && !scheduleName.startsWith(namePrefix)) {
                return false;
            }
            return true;
        }).stream().filter(s -> {
            if (state != null && !state.isBlank()) {
                return state.equals(s.getState());
            }
            return true;
        }).toList();
    }

    public PaginatedResult<Schedule> listSchedules(String groupName, String namePrefix, String state,
                                                   Integer maxResults, String nextToken, String region) {
        PaginatedResult<Schedule> page = Pagination.paginate(listSchedules(groupName, namePrefix, state, region),
                schedule -> schedule.getGroupName() + ":" + schedule.getName(),
                maxResults, nextToken, MAX_PAGE_SIZE, MAX_PAGE_SIZE, MAX_TOKEN_LENGTH,
                "ValidationException", pageNamespace("ListSchedules", region), true);
        // AWS refuses a bad token before a missing group.
        getScheduleGroup(groupName, region);
        return page;
    }

    private String pageNamespace(String operation, String region) {
        return "scheduler:" + operation + ":" + regionResolver.getAccountId() + ":" + region;
    }

    // ──────────────────────────── Helpers ────────────────────────────

    public static boolean isValidName(String name) {
        return name != null && NAME_PATTERN.matcher(name).matches();
    }

    private void validateName(String name) {
        if (name == null || name.isBlank()) {
            throw new AwsException("ValidationException", "Name is required.", 400);
        }
        if (!isValidName(name)) {
            throw new AwsException("ValidationException",
                    "Name must match pattern [0-9a-zA-Z-_.]{1,64}: " + name, 400);
        }
    }

    private Schedule requireSchedule(String name, String group, String region) {
        getScheduleGroup(group, region);
        return scheduleStore.get(scheduleKey(region, group, name)).orElseThrow(() -> new AwsException(
                "ResourceNotFoundException", "Schedule " + name + " does not exist.", 404));
    }

    private static AwsException groupNotFound(String name) {
        return new AwsException("ResourceNotFoundException", "Schedule group " + name + " does not exist.", 404);
    }

    private static AwsException defaultGroupIsFixed() {
        return new AwsException("ValidationException",
                "This operation cannot be performed on schedule group " + DEFAULT_GROUP + ".", 400);
    }

    private String resolveAndValidateGroup(String groupName) {
        if (groupName == null || groupName.isBlank()) {
            return DEFAULT_GROUP;
        }
        validateName(groupName);
        return groupName;
    }

    private void validateScheduleRequest(ScheduleRequest req, String region) {
        if (req.getScheduleExpression() == null || req.getScheduleExpression().isBlank()) {
            throw SmithyValidationErrors.validationException(
                    SmithyValidationErrors.notNull("scheduleExpression"));
        }
        if (req.getScheduleExpression().length() > 256) {
            throw SmithyValidationErrors.validationException(
                    "Value '" + req.getScheduleExpression()
                            + "' at 'scheduleExpression' failed to satisfy constraint: Member must have length less than or equal to 256");
        }
        if (req.getFlexibleTimeWindow() == null) {
            throw SmithyValidationErrors.validationException(
                    SmithyValidationErrors.notNull("flexibleTimeWindow"));
        }
        String flexibleTimeWindowMode = req.getFlexibleTimeWindow().getMode();
        if (flexibleTimeWindowMode == null || flexibleTimeWindowMode.isBlank()) {
            throw SmithyValidationErrors.validationException(
                    SmithyValidationErrors.notNull("flexibleTimeWindow.mode"));
        }
        flexibleTimeWindowMode = flexibleTimeWindowMode.trim();
        if (!"OFF".equals(flexibleTimeWindowMode) && !"FLEXIBLE".equals(flexibleTimeWindowMode)) {
            throw SmithyValidationErrors.validationException(
                    "Value '" + flexibleTimeWindowMode + "' at 'flexibleTimeWindow.mode' failed to satisfy constraint: Member must satisfy enum value set: [OFF, FLEXIBLE]");
        }
        if (req.getTarget() == null) {
            throw SmithyValidationErrors.validationException(
                    SmithyValidationErrors.notNull("target"));
        }
        if (req.getTarget().getArn() == null || req.getTarget().getArn().isBlank()) {
            throw SmithyValidationErrors.validationException(
                    SmithyValidationErrors.notNull("target.arn"));
        }
        if (req.getTarget().getRoleArn() == null || req.getTarget().getRoleArn().isBlank()) {
            throw SmithyValidationErrors.validationException(
                    SmithyValidationErrors.notNull("target.roleArn"));
        }
        if (req.getTarget().getRoleArn().length() > 1600) {
            throw SmithyValidationErrors.validationException(
                    "Value '" + req.getTarget().getRoleArn()
                            + "' at 'target.roleArn' failed to satisfy constraint: Member must have length less than or equal to 1600");
        }
        if (!ROLE_ARN_PATTERN.matcher(req.getTarget().getRoleArn()).matches()) {
            throw SmithyValidationErrors.validationException(
                    "Value '" + req.getTarget().getRoleArn()
                            + "' at 'target.roleArn' failed to satisfy constraint: Member must satisfy regular expression pattern: "
                            + ROLE_ARN_MODEL_PATTERN);
        }
        if (req.getTarget().getDeadLetterConfig() != null
                && (req.getTarget().getDeadLetterConfig().getArn() == null
                || req.getTarget().getDeadLetterConfig().getArn().isBlank())) {
            throw SmithyValidationErrors.validationException(
                    SmithyValidationErrors.notNull("target.deadLetterConfig.arn"));
        }
        requireValidPartitionKey(req.getTarget().getKinesisParameters());
        requireDetailTypeAndSource(req.getTarget().getEventBridgePutEventsV2Parameters());
        String input = req.getTarget().getInput();
        if (input != null && input.isEmpty()) {
            throw SmithyValidationErrors.validationException(
                    SmithyValidationErrors.lengthTooShort("target.input", input, 1));
        }
        if (!regionResolver.getAccountId().equals(AwsArnUtils.parse(req.getTarget().getRoleArn()).accountId())) {
            throw new AwsException("AccessDeniedException", "Cross-account pass role is not allowed.", 403);
        }
        try {
            SchedulerExpressionParser.resolveZone(req.getScheduleExpressionTimezone());
        } catch (DateTimeException e) {
            throw new AwsException("ValidationException",
                    "Invalid timezone " + req.getScheduleExpressionTimezone() + ".", 400);
        }
        String targetArn = req.getTarget().getArn();
        if (AwsArnUtils.isArnFor(targetArn, "scheduler")) {
            UniversalTargetInput.requireValid(targetArn, input);
        } else {
            TemplatedTargetArn.requireValid(targetArn, region);
            TemplatedTargetInput.requireValid(targetArn, input);
            TemplatedTargetParameters.requireValid(req.getTarget());
        }
        if ("FLEXIBLE".equals(flexibleTimeWindowMode)
                && req.getFlexibleTimeWindow().getMaximumWindowInMinutes() == null) {
            throw new AwsException("ValidationException",
                    "MaximumWindowInMinutes must be provided when FlexibleTimeWindowMode is set to FLEXIBLE.", 400);
        }
        if ("OFF".equals(flexibleTimeWindowMode)
                && req.getFlexibleTimeWindow().getMaximumWindowInMinutes() != null) {
            throw new AwsException("ValidationException",
                    "MaximumWindowInMinutes must not be provided when FlexibleTimeWindowMode is set to OFF.", 400);
        }
    }

    /** AWS looks up the group and the schedule before it reads the expression. */
    private static void validateExpression(ScheduleRequest req) {
        try {
            SchedulerExpressionParser.validate(req.getScheduleExpression(), req.getScheduleExpressionTimezone());
        } catch (IllegalArgumentException | DateTimeException | ArithmeticException e) {
            throw new AwsException("ValidationException",
                    "Invalid Schedule Expression " + req.getScheduleExpression() + ".", 400);
        }
    }

    private static void requireValidPartitionKey(KinesisParameters kinesis) {
        if (kinesis == null) {
            return;
        }
        String path = "target.kinesisParameters.partitionKey";
        String partitionKey = kinesis.getPartitionKey();
        String violation = partitionKey == null ? SmithyValidationErrors.notNull(path)
                : SmithyValidationErrors.lengthOutOfRange(path, partitionKey, 1, 256);
        if (violation != null) {
            throw SmithyValidationErrors.validationException(violation);
        }
    }

    private static void requireDetailTypeAndSource(EventBridgePutEventsV2Parameters events) {
        if (events == null) {
            return;
        }
        List<String> violations = new ArrayList<>();
        if (events.detailType() == null) {
            violations.add(SmithyValidationErrors.notNull("target.eventBridgePutEventsV2Parameters.detailType"));
        }
        if (events.source() == null) {
            violations.add(SmithyValidationErrors.notNull("target.eventBridgePutEventsV2Parameters.source"));
        }
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.validationException(violations);
        }
    }

    private void requireRoleSchedulerCanAssume(Schedule schedule) {
        String partition = AwsArnUtils.parse(schedule.getArn()).partition();
        if (!partition.equals(AwsArnUtils.parse(schedule.getTarget().getRoleArn()).partition())) {
            throw new AwsException("ValidationException",
                    "The execution role you provide must belong to \"" + partition + "\" partition.", 400);
        }
        Optional<String> refusal = assumeRefusal.apply(schedule);
        if (refusal.isPresent()) {
            LOG.debugv("Schedule {0} names a role Scheduler cannot assume: {1}", schedule.getArn(), refusal.get());
            throw new AwsException("ValidationException",
                    "The execution role you provide must allow AWS EventBridge Scheduler to assume the role.", 400);
        }
    }

    private String buildGroupArn(String region, String name) {
        return regionResolver.buildArn("scheduler", region, GROUP_RESOURCE + name);
    }

    private static String groupKey(String region, String name) {
        return "group:" + region + ":" + name;
    }

    private String buildScheduleArn(String region, String groupName, String name) {
        return regionResolver.buildArn("scheduler", region, "schedule/" + groupName + "/" + name);
    }

    private static String scheduleKey(String region, String groupName, String name) {
        return "schedule:" + region + ":" + groupName + ":" + name;
    }
}
