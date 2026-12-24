package io.floci.aws.services.backup;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.backup.model.ProtectedResourceConditions;
import io.floci.aws.services.backup.model.RecoveryPointSelection;
import io.floci.aws.services.backup.model.RestoreTestingPlan;
import io.floci.aws.services.backup.model.RestoreTestingSelection;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;

import java.time.Clock;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

/**
 * AWS Backup restore testing: plans and their selections. Both are stored and never run: no schedule fires, no recovery
 * point is picked and nothing is restored. The answers are AWS's, as recorded in its public conformance fixtures
 * ({@code aws/aws-emulator-evaluation-suite}, {@code wire/backup}); {@link BackupRestoreTestingRules} holds the refusals.
 */
@ApplicationScoped
public class BackupRestoreTestingService {

    private static final String PLAN_TYPE = "restore-testing-plan";
    private static final PlanSettings PLAN_DEFAULTS = new PlanSettings(
            new RecoveryPointSelection(null, List.of(), null, null, 30), null, "Etc/UTC", 24);
    private static final SelectionSettings SELECTION_DEFAULTS = new SelectionSettings(null, List.of("*"),
            new ProtectedResourceConditions(List.of(), List.of()), Map.of(), 0);
    private static final int MAX_PAGE = 1000;

    private final StorageBackend<String, RestoreTestingPlan> planStore;
    private final StorageBackend<String, RestoreTestingSelection> selectionStore;
    private final RegionResolver regionResolver;
    private final Clock clock;
    private final Object lock = new Object();

    @Inject
    public BackupRestoreTestingService(StorageFactory storageFactory, RegionResolver regionResolver) {
        this(storageFactory, regionResolver, Clock.systemUTC());
    }

    BackupRestoreTestingService(StorageFactory storageFactory, RegionResolver regionResolver, Clock clock) {
        this.planStore = storageFactory.create("backup", "backup-restore-testing-plans.json",
                new TypeReference<>() {});
        this.selectionStore = storageFactory.create("backup", "backup-restore-testing-selections.json",
                new TypeReference<>() {});
        this.regionResolver = regionResolver;
        this.clock = clock;
    }

    // ── Plans ──────────────────────────────────────────────────────────────────

    /** The members of a plan a caller sets; one left out is null. */
    public record PlanSettings(RecoveryPointSelection recoveryPointSelection, String scheduleExpression,
                               String scheduleExpressionTimezone, Integer startWindowHours) {

        /** These settings, with {@code base}'s wherever one was left out. */
        PlanSettings over(PlanSettings base) {
            return new PlanSettings(over(recoveryPointSelection, base.recoveryPointSelection),
                    orElse(scheduleExpression, base.scheduleExpression),
                    orElse(scheduleExpressionTimezone, base.scheduleExpressionTimezone),
                    orElse(startWindowHours, base.startWindowHours));
        }

        private static RecoveryPointSelection over(RecoveryPointSelection sent, RecoveryPointSelection base) {
            return sent == null ? base : new RecoveryPointSelection(orElse(sent.algorithm(), base.algorithm()),
                    orElse(sent.excludeVaults(), base.excludeVaults()),
                    orElse(sent.includeVaults(), base.includeVaults()),
                    orElse(sent.recoveryPointTypes(), base.recoveryPointTypes()),
                    orElse(sent.selectionWindowDays(), base.selectionWindowDays()));
        }
    }

    /** Creates a plan; a repeat under the same name and {@code CreatorRequestId} answers the first one, as on AWS. */
    public RestoreTestingPlan createPlan(String name, PlanSettings settings, Map<String, String> tags,
                                         String creatorRequestId, String region) {
        BackupRestoreTestingRules.requireModelledPlan(name, settings);
        BackupRestoreTestingRules.requirePlanName(name);
        PlanSettings complete = settings.over(PLAN_DEFAULTS);
        BackupRestoreTestingRules.requirePlan(complete);
        BackupRestoreTestingRules.requireTagValues(tags);
        synchronized (lock) {
            Optional<RestoreTestingPlan> existing = planStore.get(key(region, name));
            if (existing.isPresent()) {
                if (creatorRequestId != null && creatorRequestId.equals(existing.get().getCreatorRequestId())) {
                    return existing.get();
                }
                throw BackupRestoreTestingException.planExists(name, regionResolver.getAccountId());
            }
            RestoreTestingPlan plan = new RestoreTestingPlan();
            plan.setRestoreTestingPlanName(name);
            plan.setRestoreTestingPlanArn(regionResolver.buildArn("backup", region,
                    PLAN_TYPE + ":" + name + "-" + UUID.randomUUID()));
            plan.setCreatorRequestId(creatorRequestId);
            set(plan, complete);
            plan.setCreationTimeMillis(clock.millis());
            plan.setLastUpdateTimeMillis(plan.getCreationTimeMillis());
            plan.setTags(new HashMap<>(tags));
            planStore.put(key(region, name), plan);
            return plan;
        }
    }

    public RestoreTestingPlan getPlan(String name, String region) {
        return planStore.get(key(region, name)).orElseThrow(BackupRestoreTestingException::planNotFound);
    }

    /** UpdateRestoreTestingPlan: a member left out is kept, one of {@code RecoveryPointSelection} included. */
    public RestoreTestingPlan updatePlan(String name, PlanSettings settings, String region) {
        BackupRestoreTestingRules.requireModelledPlanUpdate(settings);
        synchronized (lock) {
            RestoreTestingPlan plan = getPlan(name, region);
            PlanSettings complete = settings.over(new PlanSettings(plan.getRecoveryPointSelection(),
                    plan.getScheduleExpression(), plan.getScheduleExpressionTimezone(), plan.getStartWindowHours()));
            BackupRestoreTestingRules.requirePlan(complete);
            set(plan, complete);
            plan.setLastUpdateTimeMillis(clock.millis());
            planStore.put(key(region, name), plan);
            return plan;
        }
    }

    /** Deletes a plan that holds no selection; one that does not exist is no error, as on AWS. */
    public void deletePlan(String name, String region) {
        synchronized (lock) {
            if (!selections(name, region).isEmpty()) {
                throw BackupRestoreTestingException.planHoldsSelections(name);
            }
            planStore.delete(key(region, name));
        }
    }

    public PaginatedResult<RestoreTestingPlan> listPlans(Integer maxResults, String nextToken, String region) {
        List<RestoreTestingPlan> all = plans(region).stream()
                .sorted(Comparator.comparing(RestoreTestingPlan::getRestoreTestingPlanName))
                .toList();
        return page(all, RestoreTestingPlan::getRestoreTestingPlanName, maxResults, nextToken,
                "restore-testing-plans", region);
    }

    private static void set(RestoreTestingPlan plan, PlanSettings settings) {
        plan.setRecoveryPointSelection(settings.recoveryPointSelection());
        plan.setScheduleExpression(settings.scheduleExpression());
        plan.setScheduleExpressionTimezone(settings.scheduleExpressionTimezone());
        plan.setStartWindowHours(settings.startWindowHours());
    }

    private List<RestoreTestingPlan> plans(String region) {
        return planStore.scan(k -> k.startsWith(region + ":"));
    }

    // ── Selections ─────────────────────────────────────────────────────────────

    /** The members of a selection a caller can change; one left out is null. */
    public record SelectionSettings(String iamRoleArn, List<String> protectedResourceArns,
                                    ProtectedResourceConditions protectedResourceConditions,
                                    Map<String, String> restoreMetadataOverrides, Integer validationWindowHours) {

        /** These settings, with {@code base}'s wherever one was left out. */
        SelectionSettings over(SelectionSettings base) {
            return new SelectionSettings(orElse(iamRoleArn, base.iamRoleArn),
                    orElse(protectedResourceArns, base.protectedResourceArns),
                    over(protectedResourceConditions, base.protectedResourceConditions),
                    orElse(restoreMetadataOverrides, base.restoreMetadataOverrides),
                    orElse(validationWindowHours, base.validationWindowHours));
        }

        /** Conditions are replaced whole, unlike a plan's selection: a list left out is emptied, as on AWS (probed). */
        private static ProtectedResourceConditions over(ProtectedResourceConditions sent,
                                                        ProtectedResourceConditions base) {
            return sent == null ? base : new ProtectedResourceConditions(orElse(sent.stringEquals(), List.of()),
                    orElse(sent.stringNotEquals(), List.of()));
        }
    }

    /** Creates a selection; a repeat under the same name and {@code CreatorRequestId} answers the first one. */
    public RestoreTestingSelection createSelection(String planName, String name, String resourceType,
                                                   SelectionSettings settings, String creatorRequestId,
                                                   String region) {
        BackupRestoreTestingRules.requireModelledSelection(name, resourceType, settings);
        BackupRestoreTestingRules.requireSelectionNameAndType(name, resourceType);
        SelectionSettings complete = settings.over(SELECTION_DEFAULTS);
        BackupRestoreTestingRules.requireSelection(resourceType, complete);
        synchronized (lock) {
            getPlan(planName, region);
            Optional<RestoreTestingSelection> existing = selectionStore.get(key(region, planName, name));
            if (existing.isPresent()) {
                if (creatorRequestId != null && creatorRequestId.equals(existing.get().getCreatorRequestId())) {
                    return existing.get();
                }
                throw BackupRestoreTestingException.selectionExists(planName, name, regionResolver.getAccountId());
            }
            RestoreTestingSelection selection = new RestoreTestingSelection();
            selection.setRestoreTestingSelectionName(name);
            selection.setRestoreTestingPlanName(planName);
            selection.setCreatorRequestId(creatorRequestId);
            selection.setProtectedResourceType(resourceType);
            set(selection, complete);
            selection.setCreationTimeMillis(clock.millis());
            selection.setLastUpdateTimeMillis(selection.getCreationTimeMillis());
            selectionStore.put(key(region, planName, name), selection);
            return selection;
        }
    }

    public RestoreTestingSelection getSelection(String planName, String name, String region) {
        getPlan(planName, region);
        return selectionStore.get(key(region, planName, name))
                .orElseThrow(BackupRestoreTestingException::selectionNotFound);
    }

    /** UpdateRestoreTestingSelection: a member left out is kept. */
    public RestoreTestingSelection updateSelection(String planName, String name, SelectionSettings settings,
                                                   String region) {
        BackupRestoreTestingRules.requireModelledSelectionUpdate(settings);
        synchronized (lock) {
            RestoreTestingSelection selection = getSelection(planName, name, region);
            SelectionSettings complete = settings.over(new SelectionSettings(selection.getIamRoleArn(),
                    selection.getProtectedResourceArns(), selection.getProtectedResourceConditions(),
                    selection.getRestoreMetadataOverrides(), selection.getValidationWindowHours()));
            BackupRestoreTestingRules.requireSelection(selection.getProtectedResourceType(), complete);
            set(selection, complete);
            selection.setLastUpdateTimeMillis(clock.millis());
            selectionStore.put(key(region, planName, name), selection);
            return selection;
        }
    }

    /** Deletes a selection; one the plan does not hold is no error, as on AWS, but a missing plan is. */
    public void deleteSelection(String planName, String name, String region) {
        synchronized (lock) {
            getPlan(planName, region);
            selectionStore.delete(key(region, planName, name));
        }
    }

    public PaginatedResult<RestoreTestingSelection> listSelections(String planName, Integer maxResults,
                                                                   String nextToken, String region) {
        getPlan(planName, region);
        List<RestoreTestingSelection> all = selections(planName, region).stream()
                .sorted(Comparator.comparing(RestoreTestingSelection::getRestoreTestingSelectionName))
                .toList();
        return page(all, RestoreTestingSelection::getRestoreTestingSelectionName, maxResults, nextToken,
                "restore-testing-selections:" + planName, region);
    }

    private static void set(RestoreTestingSelection selection, SelectionSettings settings) {
        selection.setIamRoleArn(settings.iamRoleArn());
        selection.setProtectedResourceArns(settings.protectedResourceArns());
        selection.setProtectedResourceConditions(settings.protectedResourceConditions());
        selection.setRestoreMetadataOverrides(settings.restoreMetadataOverrides());
        selection.setValidationWindowHours(settings.validationWindowHours());
    }

    private List<RestoreTestingSelection> selections(String planName, String region) {
        return selectionStore.scan(k -> k.startsWith(key(region, planName, "")));
    }

    // ── Tags and IAM ───────────────────────────────────────────────────────────

    /** Whether {@code arn} is a restore testing plan ARN, whose tags this service holds. */
    static boolean isPlanArn(String arn) {
        return AwsArnUtils.isArnFor(arn, "backup", PLAN_TYPE);
    }

    /** The ARN the caller's plan of {@code name} in the Region is stored under, for IAM. */
    Optional<String> planArn(String name, String region) {
        return planStore.get(key(region, name)).map(RestoreTestingPlan::getRestoreTestingPlanArn);
    }

    public Map<String, String> listTags(String arn) {
        synchronized (lock) {
            return new HashMap<>(taggedPlan(arn).getTags());
        }
    }

    public void tagResource(String arn, Map<String, String> tags) {
        if (tags.values().stream().anyMatch(value -> value.length() > BackupRestoreTestingRules.MAX_TAG_VALUE)) {
            throw BackupTagRefusals.valueTooLong();
        }
        synchronized (lock) {
            RestoreTestingPlan plan = taggedPlan(arn);
            plan.getTags().putAll(tags);
            planStore.put(key(regionResolver.regionOf(arn), plan.getRestoreTestingPlanName()), plan);
        }
    }

    public void untagResource(String arn, List<String> tagKeys) {
        synchronized (lock) {
            RestoreTestingPlan plan = taggedPlan(arn);
            tagKeys.forEach(plan.getTags()::remove);
            planStore.put(key(regionResolver.regionOf(arn), plan.getRestoreTestingPlanName()), plan);
        }
    }

    /** The tags of the plan {@code arn} names, for an IAM {@code aws:ResourceTag} condition; none if it names nothing. */
    Map<String, String> storedTags(String arn) {
        synchronized (lock) {
            return findPlan(arn).map(RestoreTestingPlan::getTags).map(StoredResourceArns::withEmptyValues)
                    .orElse(Map.of());
        }
    }

    private RestoreTestingPlan taggedPlan(String arn) {
        return findPlan(arn).orElseThrow(BackupAuditException::cannotFindResource);
    }

    private Optional<RestoreTestingPlan> findPlan(String arn) {
        if (!isPlanArn(arn) || !regionResolver.inRequestRegion(arn)) {
            return Optional.empty();
        }
        return plans(regionResolver.regionOf(arn)).stream()
                .filter(p -> arn.equals(p.getRestoreTestingPlanArn()))
                .findFirst();
    }

    // ── Helpers ────────────────────────────────────────────────────────────────

    private static <T> T orElse(T sent, T other) {
        return sent == null ? other : sent;
    }

    private <T> PaginatedResult<T> page(List<T> all, Function<T, String> cursorOf, Integer maxResults,
                                        String nextToken, String kind, String region) {
        String namespace = "backup:" + kind + ":" + regionResolver.getAccountId() + ":" + region;
        return Pagination.paginate(all, cursorOf, maxResults == null ? MAX_PAGE : maxResults, nextToken, namespace,
                token -> new BackupRestoreTestingException("InvalidParameterValueException", "Next token is invalid.",
                        "ERROR_RT_0023"));
    }

    private static String key(String region, String name) {
        return region + ":" + name;
    }

    private static String key(String region, String planName, String selectionName) {
        return region + ":" + planName + ":" + selectionName;
    }
}
