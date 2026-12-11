package io.floci.aws.services.ssm;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.Resettable;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.Reservation;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.ssm.model.AssociationExecution;
import io.floci.aws.services.ssm.model.AssociationExecutionTarget;
import io.floci.aws.services.ssm.model.InstanceInformation;
import io.floci.aws.services.ssm.model.SsmAssociation;
import io.floci.core.storage.StorageBackend;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Simulates SSM State Manager association execution, scheduling, and compliance reporting.
 *
 * <p>Associations are evaluated against registered managed instances in {@link SsmCommandService}
 * (matched by {@code InstanceId}, {@code InstanceIds}, {@code tag:<key>}, or {@code tag-key}).
 * For {@code AWS-UpdateSSMAgent}, agent version upgrades and {@code allowDowngrade} rules are
 * applied directly to each matching {@link InstanceInformation}.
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
    private static final Pattern RATE_PATTERN = Pattern.compile(
            "^rate\\(\\s*(\\d+)\\s+(minute|minutes|hour|hours|day|days)\\s*\\)$",
            Pattern.CASE_INSENSITIVE);
    private static final List<String> SEVERITY_RANK = List.of(
            "CRITICAL", "HIGH", "MEDIUM", "LOW", "INFORMATIONAL", "UNSPECIFIED");

    private final StorageBackend<String, AssociationExecution> executionStore;
    private final StorageBackend<String, AssociationExecutionTarget> targetStore;
    private final SsmService ssmService;
    private final SsmCommandService commandService;
    private final Ec2Service ec2Service;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final ScheduledExecutorService scheduler;
    private final Map<ScheduleKey, ScheduledRun> scheduledRuns = new ConcurrentHashMap<>();

    @Inject
    public SsmStateManagerService(
            StorageFactory storageFactory,
            SsmService ssmService,
            SsmCommandService commandService,
            Ec2Service ec2Service,
            RegionResolver regionResolver,
            ObjectMapper objectMapper) {
        this(
                storageFactory.create("ssm", "ssm-association-executions.json", new TypeReference<>() {}),
                storageFactory.create("ssm", "ssm-association-execution-targets.json", new TypeReference<>() {}),
                ssmService,
                commandService,
                ec2Service,
                regionResolver,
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
            RegionResolver regionResolver,
            ObjectMapper objectMapper,
            Clock clock,
            boolean startScheduler) {
        this.executionStore = executionStore;
        this.targetStore = targetStore;
        this.ssmService = ssmService;
        this.commandService = commandService;
        this.ec2Service = ec2Service;
        this.regionResolver = regionResolver;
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

    @Override
    public void clear() {
        scheduledRuns.clear();
    }

    // ── Association lifecycle hooks ─────────────────────────────────────────

    public synchronized SsmAssociation onAssociationCreated(SsmAssociation association, String region) {
        registerSchedule(association, region, clock.instant());
        if (!association.isApplyOnlyAtCronInterval()) {
            executeAssociation(association, region);
        }
        return association;
    }

    public synchronized SsmAssociation onAssociationUpdated(SsmAssociation association, String region) {
        registerSchedule(association, region, clock.instant());
        if (!association.isApplyOnlyAtCronInterval()) {
            executeAssociation(association, region);
        }
        return association;
    }

    public synchronized void onAssociationDeleted(String associationId, String region) {
        String accountId = currentAccountId();
        scheduledRuns.remove(new ScheduleKey(accountId, region, associationId));
        String execPrefix = executionPrefix(region, associationId);
        for (String key : executionStore.keys()) {
            if (key.startsWith(execPrefix)) {
                executionStore.delete(key);
            }
        }
        String targetPrefix = targetPrefix(region, associationId);
        for (String key : targetStore.keys()) {
            if (key.startsWith(targetPrefix)) {
                targetStore.delete(key);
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
            executeAssociation(association, region);
        }
    }

    public synchronized AssociationExecution executeAssociation(SsmAssociation association, String region) {
        Instant now = clock.instant();
        String executionId = UUID.randomUUID().toString();
        List<InstanceInformation> targets = resolveMatchingInstances(association, region);

        Map<String, Integer> statusCounts = new LinkedHashMap<>();
        int failedCount = 0;

        for (InstanceInformation info : targets) {
            TargetEvaluation evaluation = evaluateTarget(association, info, region);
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
            refreshInstanceAssociationState(info, now, region);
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
        int executed = 0;
        for (Map.Entry<ScheduleKey, ScheduledRun> entry : new ArrayList<>(scheduledRuns.entrySet())) {
            ScheduleKey key = entry.getKey();
            ScheduledRun run = entry.getValue();
            if (run.nextRunAt().isAfter(now)) {
                continue;
            }
            boolean ran = RequestScopes.callAs(key.accountId(), key.region(), () -> {
                try {
                    SsmAssociation association = ssmService.describeAssociation(
                            key.associationId(), null, null, key.region());
                    executeAssociation(association, key.region());
                    return true;
                } catch (AwsException e) {
                    if ("AssociationDoesNotExist".equals(e.getErrorCode())) {
                        scheduledRuns.remove(key);
                        return false;
                    }
                    LOG.warnv("Scheduled execution failed for association {0} in {1}: {2}",
                            key.associationId(), key.region(), e.getMessage());
                    return false;
                }
            });
            if (ran) {
                executed++;
                scheduledRuns.put(key, new ScheduledRun(run.interval(), now.plus(run.interval())));
            }
        }
        return executed;
    }

    private void tickScheduledAssociations() {
        try {
            runDueScheduledAssociations(clock.instant());
        } catch (Exception e) {
            LOG.warnv("SSM State Manager scheduled tick failed: {0}", e.getMessage());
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

    private TargetEvaluation evaluateTarget(SsmAssociation association, InstanceInformation info, String region) {
        if (UPDATE_SSM_AGENT_DOCUMENT.equals(association.getName())) {
            return evaluateUpdateSsmAgent(association, info, region);
        }
        return new TargetEvaluation(
                "Success",
                "Success",
                "Association " + association.getName() + " applied to " + info.getInstanceId(),
                null);
    }

    private TargetEvaluation evaluateUpdateSsmAgent(SsmAssociation association, InstanceInformation info, String region) {
        String currentVersion = info.getAgentVersion() == null || info.getAgentVersion().isBlank()
                ? DEFAULT_AGENT_VERSION : info.getAgentVersion();
        String requestedVersion = firstParameterValue(association.getParameters(), "version");
        boolean allowDowngrade = "true".equalsIgnoreCase(
                firstParameterValue(association.getParameters(), "allowDowngrade"));
        String targetVersion = requestedVersion != null ? requestedVersion : LATEST_SSM_AGENT_VERSION;

        int cmp = compareVersions(targetVersion, currentVersion);
        if (requestedVersion != null && cmp < 0 && !allowDowngrade) {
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

    static int compareVersions(String left, String right) {
        String[] leftParts = left.split("\\.");
        String[] rightParts = right.split("\\.");
        int len = Math.max(leftParts.length, rightParts.length);
        for (int i = 0; i < len; i++) {
            int l = i < leftParts.length ? parseVersionPart(leftParts[i]) : 0;
            int r = i < rightParts.length ? parseVersionPart(rightParts[i]) : 0;
            if (l != r) {
                return Integer.compare(l, r);
            }
        }
        return 0;
    }

    private static int parseVersionPart(String part) {
        try {
            return Integer.parseInt(part.trim());
        } catch (NumberFormatException ignored) {
            return 0;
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

    private void refreshInstanceAssociationState(InstanceInformation info, Instant now, String region) {
        List<AssociationExecutionTarget> latest = latestTargetsForInstance(info.getInstanceId(), region);
        Map<String, Integer> counts = new LinkedHashMap<>();
        boolean anyFailed = false;
        for (AssociationExecutionTarget record : latest) {
            counts.merge(record.getStatus(), 1, Integer::sum);
            if ("Failed".equals(record.getStatus())) {
                anyFailed = true;
            }
        }
        String overall = anyFailed ? "Failed" : "Success";
        info.setAssociationStatus(overall);
        info.setLastAssociationExecutionDate(now);
        if (!anyFailed) {
            info.setLastSuccessfulAssociationExecutionDate(now);
        }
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

    // ── Schedule parsing ────────────────────────────────────────────────────

    private void registerSchedule(SsmAssociation association, String region, Instant now) {
        ScheduleKey key = new ScheduleKey(currentAccountId(), region, association.getAssociationId());
        Optional<Duration> interval = parseScheduleInterval(association.getScheduleExpression());
        if (interval.isPresent()) {
            scheduledRuns.put(key, new ScheduledRun(interval.get(), now.plus(interval.get())));
        } else {
            scheduledRuns.remove(key);
        }
    }

    static Optional<Duration> parseScheduleInterval(String expression) {
        if (expression == null || expression.isBlank()) {
            return Optional.empty();
        }
        Matcher matcher = RATE_PATTERN.matcher(expression.trim());
        if (!matcher.matches()) {
            return Optional.empty();
        }
        long amount = Long.parseLong(matcher.group(1));
        if (amount <= 0) {
            return Optional.empty();
        }
        String unit = matcher.group(2).toLowerCase(Locale.ROOT);
        if (unit.startsWith("minute")) {
            return Optional.of(Duration.ofMinutes(amount));
        }
        if (unit.startsWith("hour")) {
            return Optional.of(Duration.ofHours(amount));
        }
        if (unit.startsWith("day")) {
            return Optional.of(Duration.ofDays(amount));
        }
        return Optional.empty();
    }

    // ── Filters & pagination ────────────────────────────────────────────────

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
            } else if ("CreatedTime".equals(key) && exec.getCreatedTime() != null) {
                Instant filterTime = parseFilterInstant(value);
                if (filterTime != null && !matchesInstantComparison(exec.getCreatedTime(), filterTime, type)) {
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
        return switch (type) {
            case "LESS_THAN" -> actual.isBefore(target);
            case "GREATER_THAN" -> actual.isAfter(target);
            default -> actual.equals(target);
        };
    }

    private static Instant parseFilterInstant(String value) {
        try {
            return Instant.parse(value);
        } catch (Exception ignored) {
            try {
                return Instant.ofEpochSecond((long) Double.parseDouble(value));
            } catch (NumberFormatException ignoredAgain) {
                return null;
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

    private String currentAccountId() {
        return regionResolver != null ? regionResolver.getAccountId() : "000000000000";
    }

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

    private record ScheduleKey(String accountId, String region, String associationId) {}

    private record ScheduledRun(Duration interval, Instant nextRunAt) {}

    private record IndexedItem<T>(String cursor, T value) {}
}
