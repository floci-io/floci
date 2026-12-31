package io.floci.aws.services.ssm;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.Reservation;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.eventbridge.ScheduleExpressionParser;
import io.floci.aws.services.ssm.model.AssociationExecution;
import io.floci.aws.services.ssm.model.AssociationExecutionTarget;
import io.floci.aws.services.ssm.model.InstanceInformation;
import io.floci.aws.services.ssm.model.SsmAssociation;
import io.floci.core.lifecycle.Resettable;
import io.floci.core.storage.StorageBackend;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * Simulates SSM State Manager association execution, scheduling, and compliance reporting for
 * {@code AWS-UpdateSSMAgent}.
 *
 * <p>Associations for {@code AWS-UpdateSSMAgent} are evaluated against registered managed instances
 * in {@link SsmCommandService} (matched by {@code InstanceId}, {@code InstanceIds},
 * {@code tag:<key>}, or {@code tag-key}). Agent version upgrades, {@code allowDowngrade} rules,
 * and {@code MaxErrors} thresholds are applied directly to each matching {@link InstanceInformation}.
 * Associations for other documents are not simulated, so no synthetic per-node execution targets or
 * compliance items are fabricated for them.
 */
@ApplicationScoped
public class SsmStateManagerService implements Resettable {

    private static final Logger LOG = Logger.getLogger(SsmStateManagerService.class);
    static final String UPDATE_SSM_AGENT_DOCUMENT = "AWS-UpdateSSMAgent";
    static final String LATEST_SSM_AGENT_VERSION = "3.3.1957.0";
    private static final String DEFAULT_AGENT_VERSION = "3.2.2172.0";
    private static final String RESOURCE_TYPE_MANAGED_INSTANCE = "ManagedInstance";
    private static final String COMPLIANCE_TYPE_ASSOCIATION = "Association";
    private static final int MAX_START_ASSOCIATIONS_ONCE = 10;
    private static final int DEFAULT_PAGE_SIZE = 50;
    private static final int MAX_PAGE_SIZE = 50;
    private static final Pattern VERSION_PATTERN = Pattern.compile("^\\d+(\\.\\d+){1,3}$");
    private static final List<String> EXECUTION_FILTER_KEYS = List.of("ExecutionId", "Status", "CreatedTime");
    private static final List<String> EXECUTION_FILTER_TYPES = List.of("EQUAL", "LESS_THAN", "GREATER_THAN");
    private static final List<String> SEVERITY_RANK = List.of(
            "CRITICAL", "HIGH", "MEDIUM", "LOW", "INFORMATIONAL", "UNSPECIFIED");

    private final StorageBackend<String, AssociationExecution> executionStore;
    private final StorageBackend<String, AssociationExecutionTarget> targetStore;
    private final SsmService ssmService;
    private final SsmCommandService commandService;
    private final Ec2Service ec2Service;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final ScheduledExecutorService scheduler;
    private volatile boolean paused;

    @Inject
    public SsmStateManagerService(
            StorageFactory storageFactory,
            SsmService ssmService,
            SsmCommandService commandService,
            Ec2Service ec2Service,
            ObjectMapper objectMapper) {
        this(
                storageFactory.create("ssm", "ssm-association-executions.json", new TypeReference<>() {}),
                storageFactory.create("ssm", "ssm-association-execution-targets.json", new TypeReference<>() {}),
                ssmService,
                commandService,
                ec2Service,
                objectMapper,
                Clock.systemUTC(),
                true);
    }

    SsmStateManagerService(
            StorageBackend<String, AssociationExecution> executionStore,
            StorageBackend<String, AssociationExecutionTarget> targetStore,
            SsmService ssmService,
            SsmCommandService commandService,
            Ec2Service ec2Service,
            ObjectMapper objectMapper,
            Clock clock,
            boolean startScheduler) {
        this.executionStore = executionStore;
        this.targetStore = targetStore;
        this.ssmService = ssmService;
        this.commandService = commandService;
        this.ec2Service = ec2Service;
        this.objectMapper = objectMapper;
        this.clock = clock;
        if (startScheduler) {
            this.scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, "floci-ssm-state-manager");
                thread.setDaemon(true);
                return thread;
            });
            this.scheduler.scheduleAtFixedRate(this::tickScheduledAssociations, 30, 30, TimeUnit.SECONDS);
        } else {
            this.scheduler = null;
        }
    }

    @PreDestroy
    void stop() {
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
    }

    void onStart(@Observes StartupEvent event) {
        LOG.debug("SSM State Manager initialized");
    }

    @Override
    public synchronized void beforeReset() {
        paused = true;
    }

    @Override
    public void clear() {
        // Execution and target stores are cleared by StorageFactory; schedules are derived from stored associations.
    }

    @Override
    public synchronized void afterReset() {
        paused = false;
    }

    static boolean isSimulatedDocument(SsmAssociation association) {
        return association != null && UPDATE_SSM_AGENT_DOCUMENT.equals(association.getName());
    }

    // ── Association lifecycle hooks ─────────────────────────────────────────

    public synchronized SsmAssociation onAssociationCreated(SsmAssociation association, String region) {
        return applyIfImmediate(association, region);
    }

    public synchronized SsmAssociation onAssociationUpdated(SsmAssociation association, String region) {
        return applyIfImmediate(association, region);
    }

    private SsmAssociation applyIfImmediate(SsmAssociation association, String region) {
        if (isSimulatedDocument(association) && !association.isApplyOnlyAtCronInterval()) {
            executeAssociationLocked(association, region);
        }
        return association;
    }

    /**
     * Deletes an association, its recorded executions and targets, and recomputes every affected
     * managed instance's association status under the same lock used by execution.
     */
    public synchronized void deleteAssociation(String associationId, String name, String instanceId, String region) {
        SsmAssociation assoc = ssmService.describeAssociation(associationId, name, instanceId, region);
        String resolvedId = assoc.getAssociationId();
        ssmService.deleteAssociation(resolvedId, null, null, region);

        String execPrefix = executionPrefix(region, resolvedId);
        for (String key : executionStore.keys()) {
            if (key.startsWith(execPrefix)) {
                executionStore.delete(key);
            }
        }
        Set<String> affectedInstances = new LinkedHashSet<>();
        String targetPrefix = targetPrefix(region, resolvedId);
        for (String key : targetStore.keys()) {
            if (key.startsWith(targetPrefix)) {
                targetStore.get(key).ifPresent(target -> affectedInstances.add(target.getResourceId()));
                targetStore.delete(key);
            }
        }
        if (!affectedInstances.isEmpty()) {
            for (InstanceInformation info : commandService.describeInstanceInformation(region)) {
                if (affectedInstances.contains(info.getInstanceId())) {
                    refreshInstanceAssociationState(info, region);
                }
            }
        }
    }

    // ── On-demand & scheduled execution ─────────────────────────────────────

    public synchronized void startAssociationsOnce(List<String> associationIds, String region) {
        if (associationIds == null || associationIds.isEmpty()) {
            throw new AwsException("ValidationException", "AssociationIds must contain at least one ID.", 400);
        }
        if (associationIds.size() > MAX_START_ASSOCIATIONS_ONCE) {
            throw new AwsException("ValidationException",
                    "AssociationIds must not exceed " + MAX_START_ASSOCIATIONS_ONCE + " items.", 400);
        }
        List<SsmAssociation> associations = new ArrayList<>();
        for (String associationId : associationIds) {
            associations.add(ssmService.describeAssociation(associationId, null, null, region));
        }
        for (SsmAssociation association : associations) {
            if (isSimulatedDocument(association)) {
                executeAssociationLocked(association, region);
            }
        }
    }

    public synchronized AssociationExecution executeAssociation(SsmAssociation association, String region) {
        return executeAssociationLocked(association, region);
    }

    private synchronized boolean executeAssociationIfPresent(String associationId, String region, Instant now) {
        if (paused) {
            return false;
        }
        SsmAssociation association;
        try {
            association = ssmService.describeAssociation(associationId, null, null, region);
        } catch (AwsException e) {
            if ("AssociationDoesNotExist".equals(e.getErrorCode())) {
                return false;
            }
            throw e;
        }
        if (!isSimulatedDocument(association)) {
            return false;
        }
        Optional<Instant> dueAt = nextScheduledRun(association);
        if (dueAt.isEmpty() || dueAt.get().isAfter(now)) {
            return false;
        }
        executeAssociationLocked(association, region);
        return true;
    }

    private AssociationExecution executeAssociationLocked(SsmAssociation association, String region) {
        Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        String executionId = UUID.randomUUID().toString();
        List<InstanceInformation> targets = resolveMatchingInstances(association, region);
        int maxErrorsLimit = resolveMaxErrorsLimit(association.getMaxErrors(), targets.size());

        Map<String, Integer> statusCounts = new LinkedHashMap<>();
        int failedCount = 0;

        for (InstanceInformation info : targets) {
            if (maxErrorsLimit >= 0 && failedCount > maxErrorsLimit) {
                break;
            }
            TargetEvaluation evaluation = evaluateUpdateSsmAgent(association, info, region);
            if ("Failed".equals(evaluation.status())) {
                failedCount++;
            }
            statusCounts.merge(evaluation.status(), 1, Integer::sum);

            AssociationExecutionTarget targetRecord = new AssociationExecutionTarget();
            targetRecord.setAssociationId(association.getAssociationId());
            targetRecord.setAssociationVersion(association.getAssociationVersion());
            targetRecord.setExecutionId(executionId);
            targetRecord.setResourceId(info.getInstanceId());
            targetRecord.setResourceType(RESOURCE_TYPE_MANAGED_INSTANCE);
            targetRecord.setStatus(evaluation.status());
            targetRecord.setDetailedStatus(evaluation.detailedStatus());
            targetRecord.setLastExecutionDate(now);
            targetRecord.setExecutionSummary(evaluation.executionSummary());
            targetRecord.setErrorCode(evaluation.errorCode());
            targetRecord.setOutputSourceId(executionId);
            targetRecord.setOutputSourceType("RunCommand");
            targetRecord.setDocumentName(association.getName());
            targetRecord.setDocumentVersion(effectiveDocumentVersion(association));
            targetRecord.setAssociationName(association.getAssociationName());
            targetRecord.setComplianceSeverity(normalizeSeverity(association.getComplianceSeverity()));
            targetRecord.setRegion(region);

            targetStore.put(targetKey(region, association.getAssociationId(), executionId, info.getInstanceId()),
                    targetRecord);
            refreshInstanceAssociationState(info, region);
        }

        String aggregateStatus = failedCount > 0 ? "Failed" : "Success";
        AssociationExecution execution = new AssociationExecution();
        execution.setAssociationId(association.getAssociationId());
        execution.setAssociationVersion(association.getAssociationVersion());
        execution.setExecutionId(executionId);
        execution.setStatus(aggregateStatus);
        execution.setDetailedStatus(aggregateStatus);
        execution.setCreatedTime(now);
        execution.setLastExecutionDate(now);
        execution.setResourceCountByStatus(serializeStatusCounts(statusCounts));
        execution.setRegion(region);

        executionStore.put(executionKey(region, association.getAssociationId(), executionId), execution);

        association.setStatus(new SsmAssociation.AssociationStatus(aggregateStatus, aggregateStatus, now, null));
        association.setOverview(new SsmAssociation.AssociationOverview(
                aggregateStatus, aggregateStatus, statusCounts.isEmpty() ? null : statusCounts));
        association.setLastExecutionDate(now);
        if ("Success".equals(aggregateStatus)) {
            association.setLastSuccessfulExecutionDate(now);
        }
        ssmService.saveAssociation(association, region);

        LOG.debugv("Executed SSM association {0} ({1}) in {2}: executionId={3} targets={4} status={5}",
                association.getAssociationId(), association.getName(), region, executionId,
                targets.size(), aggregateStatus);
        return execution;
    }

    int runDueScheduledAssociations(Instant now) {
        if (paused) {
            return 0;
        }
        int executed = 0;
        for (SsmService.StoredAssociation stored : ssmService.listAllStoredAssociations()) {
            if (paused) {
                break;
            }
            SsmAssociation candidate = stored.association();
            if (!isSimulatedDocument(candidate)) {
                continue;
            }
            Optional<Instant> dueAt = nextScheduledRun(candidate);
            if (dueAt.isEmpty() || dueAt.get().isAfter(now)) {
                continue;
            }
            boolean ran = RequestScopes.callAs(stored.accountId(), stored.region(), () ->
                    executeAssociationIfPresent(candidate.getAssociationId(), stored.region(), now));
            if (ran) {
                executed++;
            }
        }
        return executed;
    }

    private void tickScheduledAssociations() {
        try {
            runDueScheduledAssociations(clock.instant());
        } catch (Exception e) {
            LOG.warnv(e, "SSM State Manager scheduled tick failed: {0}", e.getMessage());
        }
    }

    // ── Execution inspection APIs ───────────────────────────────────────────

    public PaginatedResult<AssociationExecution> describeAssociationExecutions(
            String associationId,
            List<ExecutionFilter> filters,
            Integer maxResults,
            String nextToken,
            String region) {
        ssmService.describeAssociation(associationId, null, null, region);
        validateExecutionFilters(filters);
        String prefix = executionPrefix(region, associationId);
        List<AssociationExecution> matching = executionStore.scan(key -> key.startsWith(prefix)).stream()
                .filter(exec -> matchesExecutionFilters(exec, filters))
                .sorted(Comparator.comparing(AssociationExecution::getCreatedTime,
                        Comparator.nullsLast(Comparator.reverseOrder()))
                        .thenComparing(AssociationExecution::getExecutionId))
                .toList();
        return paginateInOrder(matching, maxResults, nextToken,
                "DescribeAssociationExecutions:" + region + ":" + associationId);
    }

    public PaginatedResult<AssociationExecutionTarget> describeAssociationExecutionTargets(
            String associationId,
            String executionId,
            List<TargetFilter> filters,
            Integer maxResults,
            String nextToken,
            String region) {
        ssmService.describeAssociation(associationId, null, null, region);
        String execKey = executionKey(region, associationId, executionId);
        if (executionStore.get(execKey).isEmpty()) {
            throw new AwsException("AssociationExecutionDoesNotExist",
                    "The specified execution does not exist.", 400);
        }
        String prefix = targetExecutionPrefix(region, associationId, executionId);
        List<AssociationExecutionTarget> matching = targetStore.scan(key -> key.startsWith(prefix)).stream()
                .filter(target -> matchesTargetFilters(target, filters))
                .sorted(Comparator.comparing(AssociationExecutionTarget::getResourceId))
                .toList();
        return paginateInOrder(matching, maxResults, nextToken,
                "DescribeAssociationExecutionTargets:" + region + ":" + associationId + ":" + executionId);
    }

    public PaginatedResult<AssociationExecutionTarget> describeInstanceAssociationsStatus(
            String instanceId,
            Integer maxResults,
            String nextToken,
            String region) {
        List<AssociationExecutionTarget> latestPerAssociation = latestTargetsForInstance(instanceId, region);
        return paginateInOrder(latestPerAssociation, maxResults, nextToken,
                "DescribeInstanceAssociationsStatus:" + region + ":" + instanceId);
    }

    // ── Compliance APIs ─────────────────────────────────────────────────────

    public PaginatedResult<ComplianceItemView> listComplianceItems(
            List<ComplianceFilter> filters,
            List<String> resourceIds,
            List<String> resourceTypes,
            Integer maxResults,
            String nextToken,
            String region) {
        List<ComplianceItemView> items = allLatestComplianceItems(region).stream()
                .filter(item -> resourceIds == null || resourceIds.isEmpty()
                        || resourceIds.contains(item.resourceId()))
                .filter(item -> resourceTypes == null || resourceTypes.isEmpty()
                        || resourceTypes.contains(item.resourceType()))
                .filter(item -> matchesComplianceItemFilters(item, filters))
                .sorted(Comparator.comparing(ComplianceItemView::resourceId)
                        .thenComparing(ComplianceItemView::id))
                .toList();
        return paginateInOrder(items, maxResults, nextToken, "ListComplianceItems:" + region);
    }

    public PaginatedResult<ResourceComplianceSummaryView> listResourceComplianceSummaries(
            List<ComplianceFilter> filters,
            Integer maxResults,
            String nextToken,
            String region) {
        Map<String, List<ComplianceItemView>> byResource = new LinkedHashMap<>();
        for (ComplianceItemView item : allLatestComplianceItems(region)) {
            byResource.computeIfAbsent(item.resourceId(), ignored -> new ArrayList<>()).add(item);
        }

        List<ResourceComplianceSummaryView> summaries = new ArrayList<>();
        for (Map.Entry<String, List<ComplianceItemView>> entry : byResource.entrySet()) {
            ResourceComplianceSummaryView summary = summarizeResourceCompliance(entry.getKey(), entry.getValue());
            if (matchesComplianceSummaryFilters(summary, filters)) {
                summaries.add(summary);
            }
        }
        summaries.sort(Comparator.comparing(ResourceComplianceSummaryView::resourceId));
        return paginateInOrder(summaries, maxResults, nextToken, "ListResourceComplianceSummaries:" + region);
    }

    // ── Document evaluation ─────────────────────────────────────────────────

    private TargetEvaluation evaluateUpdateSsmAgent(SsmAssociation association, InstanceInformation info, String region) {
        String currentVersion = info.getAgentVersion() == null || info.getAgentVersion().isBlank()
                ? DEFAULT_AGENT_VERSION : info.getAgentVersion();
        String requestedVersion = firstParameterValue(association.getParameters(), "version");
        boolean allowDowngrade = "true".equalsIgnoreCase(
                firstParameterValue(association.getParameters(), "allowDowngrade"));

        String targetVersion;
        if (requestedVersion == null || "latest".equalsIgnoreCase(requestedVersion)) {
            targetVersion = LATEST_SSM_AGENT_VERSION;
        } else {
            if (!isValidAgentVersion(requestedVersion)) {
                return new TargetEvaluation(
                        "Failed",
                        "Failed",
                        "Invalid amazon-ssm-agent target version: " + requestedVersion,
                        "InvalidParameters");
            }
            targetVersion = requestedVersion;
        }

        int cmp = compareVersions(targetVersion, currentVersion);
        if (requestedVersion != null && !"latest".equalsIgnoreCase(requestedVersion) && cmp < 0 && !allowDowngrade) {
            return new TargetEvaluation(
                    "Failed",
                    "Failed",
                    "Downgrade of amazon-ssm-agent from " + currentVersion + " to " + targetVersion
                            + " is not allowed when allowDowngrade is false.",
                    "InvalidParameters");
        }
        if (cmp > 0 || (cmp < 0 && allowDowngrade)) {
            info.setAgentVersion(targetVersion);
            commandService.saveInstanceInformation(info, region);
            return new TargetEvaluation(
                    "Success",
                    "Success",
                    "Updated amazon-ssm-agent from " + currentVersion + " to " + targetVersion,
                    null);
        }
        return new TargetEvaluation(
                "Success",
                "Success",
                "amazon-ssm-agent is already at version " + currentVersion,
                null);
    }

    static boolean isValidAgentVersion(String version) {
        if (version == null || !VERSION_PATTERN.matcher(version).matches()) {
            return false;
        }
        for (String part : version.split("\\.")) {
            try {
                Long.parseLong(part);
            } catch (NumberFormatException ignored) {
                return false;
            }
        }
        return true;
    }

    static int compareVersions(String left, String right) {
        String[] leftParts = left.split("\\.");
        String[] rightParts = right.split("\\.");
        int len = Math.max(leftParts.length, rightParts.length);
        for (int i = 0; i < len; i++) {
            long l = i < leftParts.length ? parseVersionPart(leftParts[i]) : 0L;
            long r = i < rightParts.length ? parseVersionPart(rightParts[i]) : 0L;
            if (l != r) {
                return Long.compare(l, r);
            }
        }
        return 0;
    }

    private static long parseVersionPart(String part) {
        try {
            return Long.parseLong(part.trim());
        } catch (NumberFormatException ignored) {
            return 0L;
        }
    }

    static int resolveMaxErrorsLimit(String maxErrors, int totalTargets) {
        if (maxErrors == null || maxErrors.isBlank()) {
            return -1;
        }
        String trimmed = maxErrors.trim();
        try {
            if (trimmed.endsWith("%")) {
                int pct = Integer.parseInt(trimmed.substring(0, trimmed.length() - 1).trim());
                if (pct < 0) {
                    return -1;
                }
                return (totalTargets * pct) / 100;
            }
            int absolute = Integer.parseInt(trimmed);
            return Math.max(0, absolute);
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }

    // ── Target resolution ───────────────────────────────────────────────────

    private List<InstanceInformation> resolveMatchingInstances(SsmAssociation association, String region) {
        List<InstanceInformation> allInstances = new ArrayList<>(commandService.describeInstanceInformation(region));
        allInstances.sort(Comparator.comparing(InstanceInformation::getInstanceId));

        if (association.getInstanceId() != null && !association.getInstanceId().isBlank()) {
            String wantedId = association.getInstanceId();
            return allInstances.stream()
                    .filter(info -> wantedId.equals(info.getInstanceId()))
                    .toList();
        }
        List<SsmAssociation.Target> targets = association.getTargets();
        if (targets == null || targets.isEmpty()) {
            return List.of();
        }

        Map<String, Map<String, String>> ec2TagsCache = new LinkedHashMap<>();
        List<InstanceInformation> matched = new ArrayList<>();
        for (InstanceInformation info : allInstances) {
            if (matchesAllTargets(info, targets, region, ec2TagsCache)) {
                matched.add(info);
            }
        }
        return matched;
    }

    private boolean matchesAllTargets(InstanceInformation info, List<SsmAssociation.Target> targets,
                                      String region, Map<String, Map<String, String>> ec2TagsCache) {
        for (SsmAssociation.Target target : targets) {
            if (!matchesTarget(info, target, region, ec2TagsCache)) {
                return false;
            }
        }
        return true;
    }

    private boolean matchesTarget(InstanceInformation info, SsmAssociation.Target target,
                                  String region, Map<String, Map<String, String>> ec2TagsCache) {
        String key = target.getKey();
        List<String> values = target.getValues() == null ? List.of() : target.getValues();
        if (key == null || values.isEmpty()) {
            return false;
        }
        if ("InstanceIds".equalsIgnoreCase(key)) {
            return values.contains("*") || values.contains(info.getInstanceId());
        }
        if (key.startsWith("tag:")) {
            String tagKey = key.substring("tag:".length());
            Map<String, String> tags = ec2TagsCache.computeIfAbsent(
                    info.getInstanceId(), id -> loadEc2InstanceTags(id, region));
            String actual = tags.get(tagKey);
            return actual != null && values.contains(actual);
        }
        if ("tag-key".equalsIgnoreCase(key)) {
            Map<String, String> tags = ec2TagsCache.computeIfAbsent(
                    info.getInstanceId(), id -> loadEc2InstanceTags(id, region));
            for (String wantedKey : values) {
                if (tags.containsKey(wantedKey)) {
                    return true;
                }
            }
            return false;
        }
        return false;
    }

    private Map<String, String> loadEc2InstanceTags(String instanceId, String region) {
        if (ec2Service == null || instanceId == null) {
            return Map.of();
        }
        try {
            List<Reservation> reservations = ec2Service.describeInstances(region, List.of(instanceId), Map.of());
            Map<String, String> tags = new LinkedHashMap<>();
            for (Reservation reservation : reservations) {
                for (Instance instance : reservation.getInstances()) {
                    if (instanceId.equals(instance.getInstanceId()) && instance.getTags() != null) {
                        for (Tag tag : instance.getTags()) {
                            if (tag.getKey() != null) {
                                tags.put(tag.getKey(), tag.getValue() == null ? "" : tag.getValue());
                            }
                        }
                    }
                }
            }
            return tags;
        } catch (AwsException ignored) {
            // Managed instances registered directly via UpdateInstanceInformation may not have an EC2 record.
            return Map.of();
        }
    }

    // ── Instance association summary & compliance helpers ───────────────────

    private void refreshInstanceAssociationState(InstanceInformation info, String region) {
        String regionPrefix = region + "::";
        Map<String, AssociationExecutionTarget> latestByAssociation = new LinkedHashMap<>();
        Instant lastSuccess = null;
        for (AssociationExecutionTarget target : targetStore.scan(key -> key.startsWith(regionPrefix))) {
            if (!info.getInstanceId().equals(target.getResourceId())) {
                continue;
            }
            latestByAssociation.merge(target.getAssociationId(), target, SsmStateManagerService::newerTarget);
            Instant execDate = target.getLastExecutionDate();
            if ("Success".equals(target.getStatus()) && execDate != null
                    && (lastSuccess == null || execDate.isAfter(lastSuccess))) {
                lastSuccess = execDate;
            }
        }
        if (latestByAssociation.isEmpty()) {
            info.setAssociationStatus(null);
            info.setLastAssociationExecutionDate(null);
            info.setLastSuccessfulAssociationExecutionDate(null);
            info.setAssociationOverview(null);
            commandService.saveInstanceInformation(info, region);
            return;
        }
        Map<String, Integer> counts = new LinkedHashMap<>();
        boolean anyFailed = false;
        Instant lastExec = null;
        for (AssociationExecutionTarget record : latestByAssociation.values()) {
            counts.merge(record.getStatus(), 1, Integer::sum);
            if ("Failed".equals(record.getStatus())) {
                anyFailed = true;
            }
            Instant execDate = record.getLastExecutionDate();
            if (execDate != null && (lastExec == null || execDate.isAfter(lastExec))) {
                lastExec = execDate;
            }
        }
        info.setAssociationStatus(anyFailed ? "Failed" : "Success");
        info.setLastAssociationExecutionDate(lastExec);
        info.setLastSuccessfulAssociationExecutionDate(lastSuccess);
        info.setAssociationOverview(counts);
        commandService.saveInstanceInformation(info, region);
    }

    private List<AssociationExecutionTarget> latestTargetsForInstance(String instanceId, String region) {
        String regionPrefix = region + "::";
        Map<String, AssociationExecutionTarget> latestByAssociation = new LinkedHashMap<>();
        for (AssociationExecutionTarget target : targetStore.scan(key -> key.startsWith(regionPrefix))) {
            if (!instanceId.equals(target.getResourceId())) {
                continue;
            }
            latestByAssociation.merge(target.getAssociationId(), target, SsmStateManagerService::newerTarget);
        }
        return latestByAssociation.values().stream()
                .sorted(Comparator.comparing(AssociationExecutionTarget::getLastExecutionDate,
                        Comparator.nullsLast(Comparator.reverseOrder()))
                        .thenComparing(AssociationExecutionTarget::getAssociationId))
                .toList();
    }

    private List<ComplianceItemView> allLatestComplianceItems(String region) {
        String regionPrefix = region + "::";
        Map<String, AssociationExecutionTarget> latestByAssocAndResource = new LinkedHashMap<>();
        for (AssociationExecutionTarget target : targetStore.scan(key -> key.startsWith(regionPrefix))) {
            String key = target.getAssociationId() + "::" + target.getResourceId();
            latestByAssocAndResource.merge(key, target, SsmStateManagerService::newerTarget);
        }
        List<ComplianceItemView> items = new ArrayList<>();
        for (AssociationExecutionTarget target : latestByAssocAndResource.values()) {
            String status = "Success".equals(target.getStatus()) ? "COMPLIANT" : "NON_COMPLIANT";
            Map<String, String> details = new LinkedHashMap<>();
            if (target.getDocumentName() != null) {
                details.put("DocumentName", target.getDocumentName());
            }
            if (target.getDocumentVersion() != null) {
                details.put("DocumentVersion", target.getDocumentVersion());
            }
            if (target.getExecutionSummary() != null) {
                details.put("ExecutionSummary", target.getExecutionSummary());
            }
            items.add(new ComplianceItemView(
                    COMPLIANCE_TYPE_ASSOCIATION,
                    target.getResourceType(),
                    target.getResourceId(),
                    target.getAssociationId(),
                    target.getDocumentName(),
                    status,
                    normalizeSeverity(target.getComplianceSeverity()),
                    target.getLastExecutionDate(),
                    target.getExecutionId(),
                    "Command",
                    details));
        }
        return items;
    }

    private static ResourceComplianceSummaryView summarizeResourceCompliance(
            String resourceId, List<ComplianceItemView> items) {
        int compliantCount = 0;
        int nonCompliantCount = 0;
        Map<String, Integer> compliantSeverities = new LinkedHashMap<>();
        Map<String, Integer> nonCompliantSeverities = new LinkedHashMap<>();
        Instant latestTime = null;
        String latestExecutionId = null;

        for (ComplianceItemView item : items) {
            if ("COMPLIANT".equals(item.status())) {
                compliantCount++;
                compliantSeverities.merge(item.severity(), 1, Integer::sum);
            } else {
                nonCompliantCount++;
                nonCompliantSeverities.merge(item.severity(), 1, Integer::sum);
            }
            if (item.executionTime() != null && (latestTime == null || item.executionTime().isAfter(latestTime))) {
                latestTime = item.executionTime();
                latestExecutionId = item.executionId();
            }
        }
        String overallStatus = nonCompliantCount > 0 ? "NON_COMPLIANT" : "COMPLIANT";
        String overallSeverity = nonCompliantCount > 0
                ? highestSeverity(nonCompliantSeverities.keySet())
                : "UNSPECIFIED";
        return new ResourceComplianceSummaryView(
                COMPLIANCE_TYPE_ASSOCIATION,
                RESOURCE_TYPE_MANAGED_INSTANCE,
                resourceId,
                overallStatus,
                overallSeverity,
                latestTime,
                latestExecutionId,
                "Command",
                compliantCount,
                toSeverityCounts(compliantSeverities),
                nonCompliantCount,
                toSeverityCounts(nonCompliantSeverities));
    }

    private static SeverityCounts toSeverityCounts(Map<String, Integer> map) {
        return new SeverityCounts(
                map.getOrDefault("CRITICAL", 0),
                map.getOrDefault("HIGH", 0),
                map.getOrDefault("MEDIUM", 0),
                map.getOrDefault("LOW", 0),
                map.getOrDefault("INFORMATIONAL", 0),
                map.getOrDefault("UNSPECIFIED", 0));
    }

    private static String highestSeverity(Set<String> severities) {
        for (String rank : SEVERITY_RANK) {
            if (severities.contains(rank)) {
                return rank;
            }
        }
        return "UNSPECIFIED";
    }

    private static String normalizeSeverity(String severity) {
        if (severity == null || severity.isBlank()) {
            return "UNSPECIFIED";
        }
        String upper = severity.toUpperCase(Locale.ROOT);
        return SEVERITY_RANK.contains(upper) ? upper : "UNSPECIFIED";
    }

    private static AssociationExecutionTarget newerTarget(AssociationExecutionTarget first,
                                                          AssociationExecutionTarget second) {
        if (first.getLastExecutionDate() == null) {
            return second;
        }
        if (second.getLastExecutionDate() == null) {
            return first;
        }
        return second.getLastExecutionDate().isAfter(first.getLastExecutionDate()) ? second : first;
    }

    // ── Schedule calculation (derived from persisted association state) ─────

    static Optional<Instant> nextScheduledRun(SsmAssociation association) {
        String expr = association.getScheduleExpression();
        if (expr == null || expr.isBlank()) {
            return Optional.empty();
        }
        Instant base = association.getLastExecutionDate() != null
                ? association.getLastExecutionDate()
                : association.getCreatedDate();
        if (base == null) {
            return Optional.empty();
        }
        try {
            if (ScheduleExpressionParser.isRateExpression(expr)) {
                long millis = ScheduleExpressionParser.parseRateToMillis(expr);
                return Optional.of(base.plusMillis(millis));
            }
            if (ScheduleExpressionParser.isCronExpression(expr)) {
                ZonedDateTime next = ScheduleExpressionParser.getNextFireTime(expr, base.atZone(ZoneOffset.UTC));
                return Optional.ofNullable(next).map(ZonedDateTime::toInstant);
            }
        } catch (IllegalArgumentException ignored) {
            return Optional.empty();
        }
        return Optional.empty();
    }

    // ── Filters & pagination ────────────────────────────────────────────────

    private static void validateExecutionFilters(List<ExecutionFilter> filters) {
        if (filters == null) {
            return;
        }
        for (int i = 0; i < filters.size(); i++) {
            ExecutionFilter filter = filters.get(i);
            String path = "filters." + (i + 1) + ".member.";
            if (filter.key() == null) {
                throw SmithyValidationErrors.validationException(SmithyValidationErrors.notNull(path + "key"));
            }
            if (!EXECUTION_FILTER_KEYS.contains(filter.key())) {
                throw SmithyValidationErrors.validationException(
                        SmithyValidationErrors.notInEnum(filter.key(), path + "key", EXECUTION_FILTER_KEYS));
            }
            if (filter.value() == null) {
                throw SmithyValidationErrors.validationException(SmithyValidationErrors.notNull(path + "value"));
            }
            if (filter.value().isEmpty()) {
                throw SmithyValidationErrors.validationException(
                        SmithyValidationErrors.lengthTooShort(path + "value", filter.value(), 1));
            }
            String type = filter.type() == null ? "EQUAL" : filter.type();
            if (!EXECUTION_FILTER_TYPES.contains(type)) {
                throw SmithyValidationErrors.validationException(
                        SmithyValidationErrors.notInEnum(type, path + "type", EXECUTION_FILTER_TYPES));
            }
            if ("CreatedTime".equals(filter.key())) {
                parseFilterInstantStrict(filter.value());
            }
        }
    }

    private static boolean matchesExecutionFilters(AssociationExecution exec, List<ExecutionFilter> filters) {
        if (filters == null || filters.isEmpty()) {
            return true;
        }
        for (ExecutionFilter filter : filters) {
            String key = filter.key();
            String value = filter.value();
            String type = filter.type() == null ? "EQUAL" : filter.type();
            if ("ExecutionId".equals(key)) {
                if (!value.equals(exec.getExecutionId())) {
                    return false;
                }
            } else if ("Status".equals(key)) {
                if (!value.equalsIgnoreCase(exec.getStatus())) {
                    return false;
                }
            } else if ("CreatedTime".equals(key)) {
                Instant filterTime = parseFilterInstantStrict(value);
                if (exec.getCreatedTime() == null
                        || !matchesInstantComparison(exec.getCreatedTime(), filterTime, type)) {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean matchesTargetFilters(AssociationExecutionTarget target, List<TargetFilter> filters) {
        if (filters == null || filters.isEmpty()) {
            return true;
        }
        for (TargetFilter filter : filters) {
            String key = filter.key();
            String value = filter.value();
            if ("Status".equals(key) && !value.equalsIgnoreCase(target.getStatus())) {
                return false;
            }
            if ("ResourceId".equals(key) && !value.equals(target.getResourceId())) {
                return false;
            }
            if ("ResourceType".equals(key) && !value.equals(target.getResourceType())) {
                return false;
            }
        }
        return true;
    }

    private static boolean matchesComplianceItemFilters(ComplianceItemView item, List<ComplianceFilter> filters) {
        if (filters == null || filters.isEmpty()) {
            return true;
        }
        for (ComplianceFilter filter : filters) {
            String actual = switch (filter.key()) {
                case "ComplianceType" -> item.complianceType();
                case "Status" -> item.status();
                case "Severity" -> item.severity();
                case "ExecutionType" -> item.executionType();
                case "Id" -> item.id();
                default -> null;
            };
            if (!matchesStringFilter(actual, filter.values(), filter.type())) {
                return false;
            }
        }
        return true;
    }

    private static boolean matchesComplianceSummaryFilters(ResourceComplianceSummaryView summary,
                                                           List<ComplianceFilter> filters) {
        if (filters == null || filters.isEmpty()) {
            return true;
        }
        for (ComplianceFilter filter : filters) {
            String actual = switch (filter.key()) {
                case "ComplianceType" -> summary.complianceType();
                case "Status" -> summary.status();
                case "OverallSeverity" -> summary.overallSeverity();
                default -> null;
            };
            if (!matchesStringFilter(actual, filter.values(), filter.type())) {
                return false;
            }
        }
        return true;
    }

    private static boolean matchesStringFilter(String actual, List<String> values, String type) {
        if (values == null || values.isEmpty()) {
            return true;
        }
        String op = type == null ? "EQUAL" : type;
        if ("NOT_EQUAL".equals(op)) {
            return actual == null || !values.contains(actual);
        }
        if ("BEGIN_WITH".equals(op)) {
            return actual != null && values.stream().anyMatch(actual::startsWith);
        }
        return actual != null && values.contains(actual);
    }

    private static boolean matchesInstantComparison(Instant actual, Instant target, String type) {
        Instant actualMs = actual.truncatedTo(ChronoUnit.MILLIS);
        Instant targetMs = target.truncatedTo(ChronoUnit.MILLIS);
        return switch (type) {
            case "LESS_THAN" -> actualMs.isBefore(targetMs);
            case "GREATER_THAN" -> actualMs.isAfter(targetMs);
            default -> actualMs.equals(targetMs);
        };
    }

    private static Instant parseFilterInstantStrict(String value) {
        try {
            return Instant.parse(value);
        } catch (Exception ignored) {
            try {
                BigDecimal seconds = new BigDecimal(value.trim());
                long wholeSeconds = seconds.longValue();
                long nanos = seconds.subtract(BigDecimal.valueOf(wholeSeconds))
                        .movePointRight(9)
                        .longValue();
                return Instant.ofEpochSecond(wholeSeconds, nanos);
            } catch (Exception e) {
                throw new AwsException("ValidationException",
                        "Invalid CreatedTime filter value: " + value, 400);
            }
        }
    }

    private static <T> PaginatedResult<T> paginateInOrder(List<T> items, Integer maxResults,
                                                          String nextToken, String namespace) {
        int limit = maxResults == null ? DEFAULT_PAGE_SIZE : maxResults;
        if (limit < 1 || limit > MAX_PAGE_SIZE) {
            throw new AwsException("ValidationException",
                    "MaxResults must be between 1 and " + MAX_PAGE_SIZE + ".", 400);
        }
        List<IndexedItem<T>> indexed = new ArrayList<>(items.size());
        for (int i = 0; i < items.size(); i++) {
            indexed.add(new IndexedItem<>(String.format("%08d", i), items.get(i)));
        }
        PaginatedResult<IndexedItem<T>> page = Pagination.paginate(indexed, IndexedItem::cursor,
                limit, nextToken, namespace,
                token -> new AwsException("InvalidNextToken", "The specified token is not valid.", 400));
        return new PaginatedResult<>(page.items().stream().map(IndexedItem::value).toList(), page.nextToken());
    }

    // ── Key & serialization helpers ─────────────────────────────────────────

    private String serializeStatusCounts(Map<String, Integer> statusCounts) {
        try {
            return objectMapper.writeValueAsString(statusCounts);
        } catch (Exception e) {
            LOG.warnv("Failed to serialize association status counts: {0}", e.getMessage());
            return "{}";
        }
    }

    private static String firstParameterValue(Map<String, List<String>> parameters, String key) {
        if (parameters == null) {
            return null;
        }
        List<String> values = parameters.get(key);
        if (values == null || values.isEmpty()) {
            return null;
        }
        String first = values.get(0);
        return first == null || first.isBlank() ? null : first.trim();
    }

    private static String effectiveDocumentVersion(SsmAssociation association) {
        String version = association.getDocumentVersion();
        return version == null || version.isBlank() ? "$DEFAULT" : version;
    }

    private static String executionPrefix(String region, String associationId) {
        return region + "::" + associationId + "::";
    }

    private static String executionKey(String region, String associationId, String executionId) {
        return executionPrefix(region, associationId) + executionId;
    }

    private static String targetPrefix(String region, String associationId) {
        return region + "::" + associationId + "::";
    }

    private static String targetExecutionPrefix(String region, String associationId, String executionId) {
        return targetPrefix(region, associationId) + executionId + "::";
    }

    private static String targetKey(String region, String associationId, String executionId, String resourceId) {
        return targetExecutionPrefix(region, associationId, executionId) + resourceId;
    }

    // ── Records ─────────────────────────────────────────────────────────────

    public record ExecutionFilter(String key, String value, String type) {}

    public record TargetFilter(String key, String value) {}

    public record ComplianceFilter(String key, List<String> values, String type) {}

    public record SeverityCounts(int criticalCount, int highCount, int mediumCount,
                                 int lowCount, int informationalCount, int unspecifiedCount) {}

    public record ComplianceItemView(String complianceType, String resourceType, String resourceId,
                                     String id, String title, String status, String severity,
                                     Instant executionTime, String executionId, String executionType,
                                     Map<String, String> details) {}

    public record ResourceComplianceSummaryView(String complianceType, String resourceType, String resourceId,
                                                String status, String overallSeverity, Instant executionTime,
                                                String executionId, String executionType,
                                                int compliantCount, SeverityCounts compliantSeverity,
                                                int nonCompliantCount, SeverityCounts nonCompliantSeverity) {}

    private record TargetEvaluation(String status, String detailedStatus, String executionSummary, String errorCode) {}

    private record IndexedItem<T>(String cursor, T value) {}
}
