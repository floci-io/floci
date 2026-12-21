package io.floci.aws.services.backup;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.backup.model.ControlInputParameter;
import io.floci.aws.services.backup.model.ControlScope;
import io.floci.aws.services.backup.model.Framework;
import io.floci.aws.services.backup.model.FrameworkControl;
import io.floci.aws.services.backup.model.ReportDeliveryChannel;
import io.floci.aws.services.backup.model.ReportPlan;
import io.floci.aws.services.backup.model.ReportSetting;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;

import java.time.Clock;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * AWS Backup Audit Manager: frameworks and report plans. Both are stored, never evaluated or run: a framework's
 * controls are not checked against any resource, and a report plan produces no report. Each settles at once in the
 * state AWS reaches when deployment finishes, so no change is ever refused as in progress.
 *
 * <p>The refusals and their wording are AWS's, as probed in us-east-1. Errors are {@link BackupAuditException}s, which
 * carry AWS's body for these operations.
 */
@ApplicationScoped
public class BackupAuditService {

    static final List<String> REPORT_TEMPLATES = List.of("RESOURCE_COMPLIANCE_REPORT", "CONTROL_COMPLIANCE_REPORT",
            "BACKUP_JOB_REPORT", "COPY_JOB_REPORT", "RESTORE_JOB_REPORT", "RECOVERY_POINTS_REPORT", "SCAN_JOB_REPORT");
    private static final Set<String> COMPLIANCE_TEMPLATES = Set.of("RESOURCE_COMPLIANCE_REPORT",
            "CONTROL_COMPLIANCE_REPORT");
    private static final Set<String> FORMATS = Set.of("CSV", "JSON");
    private static final List<String> DEFAULT_FORMATS = List.of("CSV");
    private static final List<String> ALL_REGIONS = List.of("*");
    // AWS's message says 1 to 256 characters, but it accepted a 257-character name, so only the grammar is checked.
    private static final Pattern NAME = Pattern.compile("[A-Za-z][A-Za-z0-9_]*");
    private static final int MAX_PAGE = 1000;

    private final StorageBackend<String, Framework> frameworkStore;
    private final StorageBackend<String, ReportPlan> reportPlanStore;
    private final RegionResolver regionResolver;
    private final Clock clock;
    private final Object lock = new Object();

    @Inject
    public BackupAuditService(StorageFactory storageFactory, RegionResolver regionResolver) {
        this(storageFactory, regionResolver, Clock.systemUTC());
    }

    BackupAuditService(StorageFactory storageFactory, RegionResolver regionResolver, Clock clock) {
        this.frameworkStore = storageFactory.create("backup", "backup-frameworks.json", new TypeReference<>() {});
        this.reportPlanStore = storageFactory.create("backup", "backup-report-plans.json", new TypeReference<>() {});
        this.regionResolver = regionResolver;
        this.clock = clock;
    }

    // ── Frameworks ─────────────────────────────────────────────────────────────

    public Framework createFramework(String name, String description, List<FrameworkControl> controls,
                                     Map<String, String> tags, String idempotencyToken, String region) {
        if (name == null || name.isEmpty()) {
            throw BackupAuditException.missing("A framework name is required.");
        }
        if (!NAME.matcher(name).matches()) {
            throw BackupAuditException.invalid("Invalid framework name " + name + ". Framework names must be between"
                    + " 1 and 256 characters, start with a letter (A-Z and a-z), and consist only of letters, numbers"
                    + " (0-9), and underscores (_). Type a valid framework name.");
        }
        List<FrameworkControl> stored = BackupControls.validate(controls);
        checkTags("framework", name, tags);
        synchronized (lock) {
            if (idempotencyToken != null) {
                Optional<Framework> replay = frameworks(region).stream()
                        .filter(f -> idempotencyToken.equals(f.getIdempotencyToken()))
                        .findFirst();
                // A replay must repeat the controls exactly: AWS refuses one whose resource types are reordered.
                if (replay.isPresent()) {
                    if (replay.get().getFrameworkName().equals(name)
                            && replay.get().getFrameworkControls().equals(stored)) {
                        return replay.get();
                    }
                    throw frameworkExists(name);
                }
            }
            if (frameworkStore.get(key(region, name)).isPresent()
                    || frameworks(region).stream().anyMatch(f -> BackupControls.sameControls(f.getFrameworkControls(), stored))) {
                throw frameworkExists(name);
            }
            Framework framework = new Framework();
            framework.setFrameworkName(name);
            framework.setFrameworkArn(regionResolver.buildArn("backup", region,
                    "framework:" + name + "-" + UUID.randomUUID()));
            framework.setFrameworkDescription(description);
            framework.setFrameworkControls(stored);
            framework.setCreationTimeMillis(clock.millis());
            framework.setIdempotencyToken(idempotencyToken);
            framework.setTags(new HashMap<>(tags));
            frameworkStore.put(key(region, name), framework);
            return framework;
        }
    }

    /** The ARN the caller's framework of {@code name} in the Region is stored under, for IAM. */
    Optional<String> frameworkArn(String name, String region) {
        return frameworkStore.get(key(region, name)).map(Framework::getFrameworkArn);
    }

    public Framework describeFramework(String name, String region) {
        return frameworkStore.get(key(region, name))
                .orElseThrow(() -> BackupAuditException.notFound(
                        "Framework " + name + " not found in account " + regionResolver.getAccountId() + "."));
    }

    /** UpdateFramework: a description or controls left out are kept, as AWS keeps them. */
    public Framework updateFramework(String name, String description, List<FrameworkControl> controls,
                                     String region) {
        List<FrameworkControl> replacement = controls == null ? null : BackupControls.validate(controls);
        synchronized (lock) {
            Framework framework = describeFramework(name, region);
            if (replacement != null) {
                if (frameworks(region).stream()
                        .filter(f -> !f.getFrameworkName().equals(name))
                        .anyMatch(f -> BackupControls.sameControls(f.getFrameworkControls(), replacement))) {
                    throw frameworkExists(name);
                }
                framework.setFrameworkControls(replacement);
            }
            if (description != null) {
                framework.setFrameworkDescription(description);
            }
            frameworkStore.put(key(region, name), framework);
            return framework;
        }
    }

    public void deleteFramework(String name, String region) {
        synchronized (lock) {
            describeFramework(name, region);
            frameworkStore.delete(key(region, name));
        }
    }

    public PaginatedResult<Framework> listFrameworks(Integer maxResults, String nextToken, String region) {
        if (maxResults != null && maxResults < 1) {
            throw SmithyValidationErrors.validationException(
                    SmithyValidationErrors.valueTooSmall("maxResults", String.valueOf(maxResults), 1));
        }
        if (maxResults != null && maxResults > MAX_PAGE) {
            throw SmithyValidationErrors.validationException(
                    SmithyValidationErrors.valueTooLarge("maxResults", String.valueOf(maxResults), MAX_PAGE));
        }
        List<Framework> all = frameworks(region).stream()
                .sorted(Comparator.comparing(Framework::getFrameworkName))
                .toList();
        return page(all, Framework::getFrameworkName, maxResults, nextToken, "frameworks", region);
    }

    private BackupAuditException frameworkExists(String name) {
        return BackupAuditException.alreadyExists("A framework with these controls and configurations already exists"
                + " in this account " + regionResolver.getAccountId() + ". To create new framework " + name
                + ", change the number or scope of the controls.");
    }

    private List<Framework> frameworks(String region) {
        return frameworkStore.scan(k -> k.startsWith(region + ":"));
    }

    // ── Report plans ───────────────────────────────────────────────────────────

    public ReportPlan createReportPlan(String name, String description, ReportDeliveryChannel channel,
                                       ReportSetting setting, Map<String, String> tags, String idempotencyToken,
                                       String region) {
        if (name == null || name.isEmpty()) {
            throw BackupAuditException.missing("A report plan name is required.");
        }
        if (!NAME.matcher(name).matches()) {
            throw BackupAuditException.invalid("Invalid report plan name " + name + ". Report plan names must be"
                    + " between 1 and 256 characters, start with a letter (A-Z and a-z), and consist only of letters,"
                    + " numbers (0-9), and underscores (_). Type a valid report plan name.");
        }
        if (channel == null) {
            throw BackupAuditException.missing("A report delivery channel is required.");
        }
        if (setting == null) {
            throw BackupAuditException.missing("A report setting is required.");
        }
        ReportDeliveryChannel storedChannel = validChannel(channel);
        ReportSetting storedSetting = validSetting(setting);
        checkTags("report plan", name, tags);
        synchronized (lock) {
            if (idempotencyToken != null) {
                Optional<ReportPlan> replay = reportPlans(region).stream()
                        .filter(p -> idempotencyToken.equals(p.getIdempotencyToken()))
                        .findFirst();
                if (replay.isPresent()) {
                    if (replay.get().getReportPlanName().equals(name)) {
                        return replay.get();
                    }
                    throw BackupAuditException.invalid("Idempotent token " + idempotencyToken
                            + " has already been used in account " + regionResolver.getAccountId()
                            + ". Use a unique idempotent token.");
                }
            }
            if (reportPlanStore.get(key(region, name)).isPresent()) {
                throw BackupAuditException.alreadyExists("Report plan with name " + name
                        + " already exists in account " + regionResolver.getAccountId() + " .");
            }
            ReportPlan plan = new ReportPlan();
            plan.setReportPlanName(name);
            plan.setReportPlanArn(regionResolver.buildArn("backup", region,
                    "report-plan:" + name + "-" + UUID.randomUUID()));
            plan.setReportPlanDescription(description);
            plan.setReportDeliveryChannel(storedChannel);
            plan.setReportSetting(storedSetting);
            plan.setCreationTimeMillis(clock.millis());
            plan.setIdempotencyToken(idempotencyToken);
            plan.setTags(new HashMap<>(tags));
            reportPlanStore.put(key(region, name), plan);
            return plan;
        }
    }

    /** The ARN the caller's report plan of {@code name} in the Region is stored under, for IAM. */
    Optional<String> reportPlanArn(String name, String region) {
        return reportPlanStore.get(key(region, name)).map(ReportPlan::getReportPlanArn);
    }

    public ReportPlan describeReportPlan(String name, String region) {
        return reportPlanStore.get(key(region, name))
                .orElseThrow(() -> BackupAuditException.notFound(
                        "Report plan " + name + " not found in account " + regionResolver.getAccountId() + "."));
    }

    /**
     * UpdateReportPlan: each member sent replaces the stored one whole (a channel sent without {@code S3KeyPrefix}
     * clears it), each member left out is kept. The template cannot change.
     */
    public ReportPlan updateReportPlan(String name, String description, ReportDeliveryChannel channel,
                                       ReportSetting setting, String region) {
        ReportDeliveryChannel newChannel = channel == null ? null : validChannel(channel);
        ReportSetting newSetting = setting == null ? null : validSetting(setting);
        synchronized (lock) {
            ReportPlan plan = describeReportPlan(name, region);
            if (newSetting != null
                    && !newSetting.reportTemplate().equals(plan.getReportSetting().reportTemplate())) {
                throw BackupAuditException.invalid("A report plan template cannot be updated");
            }
            if (description != null) {
                plan.setReportPlanDescription(description);
            }
            if (newChannel != null) {
                plan.setReportDeliveryChannel(newChannel);
            }
            if (newSetting != null) {
                plan.setReportSetting(newSetting);
            }
            reportPlanStore.put(key(region, name), plan);
            return plan;
        }
    }

    public void deleteReportPlan(String name, String region) {
        synchronized (lock) {
            describeReportPlan(name, region);
            reportPlanStore.delete(key(region, name));
        }
    }

    public PaginatedResult<ReportPlan> listReportPlans(Integer maxResults, String nextToken, String region) {
        if (maxResults != null && (maxResults < 1 || maxResults > MAX_PAGE)) {
            throw BackupAuditException.invalid("Invalid max results " + maxResults
                    + ". Max results must be between 1 and 1,000 (inclusive). Choose a valid max results.");
        }
        List<ReportPlan> all = reportPlans(region).stream()
                .sorted(Comparator.comparing(ReportPlan::getReportPlanName))
                .toList();
        return page(all, ReportPlan::getReportPlanName, maxResults, nextToken, "report-plans", region);
    }

    private static ReportDeliveryChannel validChannel(ReportDeliveryChannel channel) {
        if (channel.s3BucketName() == null || channel.s3BucketName().isEmpty()) {
            throw BackupAuditException.missing("An S3 bucket name is required.");
        }
        List<String> formats = channel.formats() == null || channel.formats().isEmpty()
                ? DEFAULT_FORMATS : channel.formats();
        for (String format : formats) {
            if (format == null || !FORMATS.contains(format)) {
                throw BackupAuditException.invalid("Invalid delivery format " + format
                        + ". Choose one or both of the valid formats, JSON and/or CSV.");
            }
        }
        return new ReportDeliveryChannel(List.copyOf(formats), channel.s3BucketName(), channel.s3KeyPrefix());
    }

    private static ReportSetting validSetting(ReportSetting setting) {
        String template = setting.reportTemplate();
        if (template == null || template.isEmpty()) {
            throw BackupAuditException.missing("A report template is required.");
        }
        if (!REPORT_TEMPLATES.contains(template)) {
            throw BackupAuditException.invalid("Invalid report template " + template
                    + ". Supported report templates are " + String.join(", ", REPORT_TEMPLATES)
                    + ". Type a valid report template.");
        }
        List<String> frameworkArns = orEmpty(setting.frameworkArns());
        List<String> regions = orEmpty(setting.regions());
        // "*" alone covers every Region; beside a Region AWS refuses it.
        if (!regions.equals(ALL_REGIONS)) {
            for (String region : regions) {
                if (!AwsRegions.isRegionId(region)) {
                    throw BackupAuditException.invalid("Invalid parameter Regions in this request.");
                }
            }
        }
        if (COMPLIANCE_TEMPLATES.contains(template)) {
            if (frameworkArns.isEmpty()) {
                throw BackupAuditException.invalid("A collection of framework ARNs is required.");
            }
            for (String arn : frameworkArns) {
                if (!AwsArnUtils.isArnFor(arn, "backup", "framework")) {
                    throw BackupAuditException.invalid("Invalid framework ARN " + arn
                            + ". Make sure framework ARN is valid and try again.");
                }
            }
        } else if (!frameworkArns.isEmpty()) {
            throw BackupAuditException.invalid("Invalid report coverage " + frameworkArns
                    + " for selected template " + template + ". Remove it and try again.");
        }
        List<String> accounts = orEmpty(setting.accounts());
        List<String> organizationUnits = orEmpty(setting.organizationUnits());
        // AWS answered AccessDenied for any Accounts or OrganizationUnits outside an organization, so how it
        // answers a null in them is inferred from its answer for a null Region.
        if (accounts.stream().anyMatch(Objects::isNull)) {
            throw BackupAuditException.invalid("Invalid parameter Accounts in this request.");
        }
        if (organizationUnits.stream().anyMatch(Objects::isNull)) {
            throw BackupAuditException.invalid("Invalid parameter OrganizationUnits in this request.");
        }
        return new ReportSetting(template, frameworkArns, accounts, organizationUnits, regions);
    }

    /** A list member as sent, or empty when not sent; a JSON null in it stays null until a check refuses it. */
    private static List<String> orEmpty(List<String> values) {
        return values == null ? List.of() : Collections.unmodifiableList(new ArrayList<>(values));
    }

    /** AWS refuses a tag sent with a null value, naming the resource and the account. */
    private void checkTags(String kind, String name, Map<String, String> tags) {
        if (tags.values().stream().anyMatch(Objects::isNull)) {
            throw BackupAuditException.invalid("Invalid tags for " + kind + " " + name + " on account "
                    + regionResolver.getAccountId()
                    + ". Learn more (https://docs.aws.amazon.com/general/latest/gr/aws_tagging.html).");
        }
    }

    private List<ReportPlan> reportPlans(String region) {
        return reportPlanStore.scan(k -> k.startsWith(region + ":"));
    }

    // ── Tags ───────────────────────────────────────────────────────────────────

    /** Whether {@code arn} is a framework or report plan ARN, whose tags this service holds rather than BackupService. */
    static boolean isAuditArn(String arn) {
        return AwsArnUtils.isArnFor(arn, "backup", "framework") || AwsArnUtils.isArnFor(arn, "backup", "report-plan");
    }

    public Map<String, String> listTags(String arn) {
        synchronized (lock) {
            return new HashMap<>(tagsOf(arn));
        }
    }

    public void tagResource(String arn, Map<String, String> tags) {
        synchronized (lock) {
            tagsOf(arn).putAll(tags);
            store(arn);
        }
    }

    public void untagResource(String arn, List<String> tagKeys) {
        synchronized (lock) {
            tagKeys.forEach(tagsOf(arn)::remove);
            store(arn);
        }
    }

    /** The tags an {@link #isAuditArn audit ARN} names, for an IAM {@code aws:ResourceTag} condition; none if it names nothing. */
    Map<String, String> storedTags(String arn) {
        synchronized (lock) {
            return findFramework(arn).map(Framework::getTags)
                    .or(() -> findReportPlan(arn).map(ReportPlan::getTags))
                    .map(StoredResourceArns::withEmptyValues)
                    .orElse(Map.of());
        }
    }

    private Map<String, String> tagsOf(String arn) {
        return findFramework(arn).map(Framework::getTags)
                .or(() -> findReportPlan(arn).map(ReportPlan::getTags))
                .orElseThrow(BackupAuditException::cannotFindResource);
    }

    private void store(String arn) {
        findFramework(arn).ifPresent(f -> frameworkStore.put(key(regionResolver.regionOf(arn), f.getFrameworkName()), f));
        findReportPlan(arn).ifPresent(p -> reportPlanStore.put(key(regionResolver.regionOf(arn), p.getReportPlanName()), p));
    }

    private Optional<Framework> findFramework(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "backup", "framework") || !regionResolver.inRequestRegion(arn)) {
            return Optional.empty();
        }
        return frameworks(regionResolver.regionOf(arn)).stream()
                .filter(f -> arn.equals(f.getFrameworkArn()))
                .findFirst();
    }

    private Optional<ReportPlan> findReportPlan(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "backup", "report-plan") || !regionResolver.inRequestRegion(arn)) {
            return Optional.empty();
        }
        return reportPlans(regionResolver.regionOf(arn)).stream()
                .filter(p -> arn.equals(p.getReportPlanArn()))
                .findFirst();
    }

    // ── Helpers ────────────────────────────────────────────────────────────────

    private <T> PaginatedResult<T> page(List<T> all, Function<T, String> cursorOf,
                                        Integer maxResults, String nextToken, String kind, String region) {
        String namespace = "backup:" + kind + ":" + regionResolver.getAccountId() + ":" + region;
        return Pagination.paginate(all, cursorOf, maxResults == null ? MAX_PAGE : maxResults, nextToken, namespace,
                token -> BackupAuditException.invalid("Malformed Next Token"));
    }

    private static String key(String region, String name) {
        return region + ":" + name;
    }
}
