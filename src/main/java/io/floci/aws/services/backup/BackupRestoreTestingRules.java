package io.floci.aws.services.backup;

import io.floci.aws.core.common.AwsArnShapes;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.services.backup.BackupRestoreTestingService.PlanSettings;
import io.floci.aws.services.backup.BackupRestoreTestingService.SelectionSettings;
import io.floci.aws.services.backup.model.ProtectedResourceConditions;
import io.floci.aws.services.backup.model.ProtectedResourceConditions.KeyValue;
import io.floci.aws.services.backup.model.RecoveryPointSelection;

import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * What a restore testing plan and selection may hold, and how AWS refuses the rest: first the members its model
 * requires or enumerates, together in one {@code ValidationException}, then the service's own rules one at a time. The
 * wording was probed in us-east-1 on 2026-12-23; the order of the service's own rules was not.
 */
final class BackupRestoreTestingRules {

    private static final String INVALID = "InvalidParameterValueException";
    private static final String MISSING = "MissingParameterValueException";
    private static final String EVERY = "*";
    private static final Pattern NAME = Pattern.compile("[a-zA-Z0-9_]{1,50}");
    /** AWS takes any text between the parentheses, {@code cron(99 99 ? * * *)} included, and refuses {@code at(...)}. */
    private static final Pattern CRON = Pattern.compile("cron\\(.+\\)");
    private static final Pattern ACCOUNT = Pattern.compile("\\d{12}");
    private static final List<String> ALGORITHMS = List.of("RANDOM_WITHIN_WINDOW", "LATEST_WITHIN_WINDOW");
    private static final List<String> POINT_TYPES = List.of("SNAPSHOT", "CONTINUOUS");
    private static final List<String> RESOURCE_TYPES = List.of("EFS", "RDS", "FSX", "DOCUMENTDB", "NEPTUNE",
            "DYNAMODB", "REDSHIFT", "EC2", "EBS", "AURORA", "S3");
    private static final String TAG_PREFIX = "aws:ResourceTag/";
    private static final String EC2 = "EC2";
    private static final List<String> EC2_OVERRIDES = List.of("iaminstanceprofilename", "instancetype", "subnetid",
            "securitygroupids", "requireimdsv2");
    static final int MAX_TAG_VALUE = 256;
    private static final int MAX_WINDOW_HOURS = 168;
    private static final int MAX_WINDOW_DAYS = 365;

    private BackupRestoreTestingRules() {
    }

    // ── The model's constraints ────────────────────────────────────────────────

    static void requireModelledPlan(String name, PlanSettings sent) {
        List<String> violations = new ArrayList<>();
        if (sent == null) {
            violations.add(SmithyValidationErrors.notNull("restoreTestingPlan"));
        } else {
            required(violations, name, "restoreTestingPlan.restoreTestingPlanName");
            required(violations, sent.scheduleExpression(), "restoreTestingPlan.scheduleExpression");
            required(violations, sent.recoveryPointSelection(), "restoreTestingPlan.recoveryPointSelection");
            enumerated(violations, sent.recoveryPointSelection());
        }
        refuse(violations);
    }

    static void requireModelledPlanUpdate(PlanSettings sent) {
        List<String> violations = new ArrayList<>();
        required(violations, sent, "restoreTestingPlan");
        if (sent != null) {
            enumerated(violations, sent.recoveryPointSelection());
        }
        refuse(violations);
    }

    static void requireModelledSelection(String name, String resourceType, SelectionSettings sent) {
        List<String> violations = new ArrayList<>();
        if (sent == null) {
            violations.add(SmithyValidationErrors.notNull("restoreTestingSelection"));
        } else {
            required(violations, name, "restoreTestingSelection.restoreTestingSelectionName");
            required(violations, resourceType, "restoreTestingSelection.protectedResourceType");
            required(violations, sent.iamRoleArn(), "restoreTestingSelection.iamRoleArn");
            conditions(violations, sent.protectedResourceConditions());
        }
        refuse(violations);
    }

    static void requireModelledSelectionUpdate(SelectionSettings sent) {
        List<String> violations = new ArrayList<>();
        required(violations, sent, "restoreTestingSelection");
        if (sent != null) {
            conditions(violations, sent.protectedResourceConditions());
        }
        refuse(violations);
    }

    private static void required(List<String> violations, Object value, String path) {
        if (value == null) {
            violations.add(SmithyValidationErrors.notNull(path));
        }
    }

    private static void enumerated(List<String> violations, RecoveryPointSelection sent) {
        String path = "restoreTestingPlan.recoveryPointSelection";
        if (sent == null) {
            return;
        }
        if (sent.algorithm() != null && !ALGORITHMS.contains(sent.algorithm())) {
            violations.add(SmithyValidationErrors.notInEnum(sent.algorithm(), path + ".algorithm", ALGORITHMS));
        }
        if (sent.recoveryPointTypes() != null && !new HashSet<>(POINT_TYPES).containsAll(sent.recoveryPointTypes())) {
            violations.add(SmithyValidationErrors.notAllInEnum(sent.recoveryPointTypes(), path + ".recoveryPointTypes",
                    POINT_TYPES));
        }
    }

    private static void conditions(List<String> violations, ProtectedResourceConditions sent) {
        if (sent != null) {
            String path = "restoreTestingSelection.protectedResourceConditions.";
            pairs(violations, sent.stringEquals(), path + "stringEquals");
            pairs(violations, sent.stringNotEquals(), path + "stringNotEquals");
        }
    }

    private static void pairs(List<String> violations, List<KeyValue> pairs, String path) {
        if (pairs == null) {
            return;
        }
        for (int i = 0; i < pairs.size(); i++) {
            String member = path + "." + (i + 1) + ".member";
            required(violations, pairs.get(i).key(), member + ".key");
            required(violations, pairs.get(i).value(), member + ".value");
        }
    }

    private static void refuse(List<String> violations) {
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.validationException(violations);
        }
    }

    // ── The service's own rules ────────────────────────────────────────────────

    static void requirePlanName(String name) {
        require(NAME.matcher(name).matches(), "ERROR_RT_0020", "Invalid restore testing plan name.");
    }

    static void requireTagValues(Map<String, String> tags) {
        for (String value : tags.values()) {
            require(value != null && value.length() <= MAX_TAG_VALUE, "ERROR_RT_0040",
                    "Tag value must be between 0 and 256 characters and must not be null.");
        }
    }

    /** Checks a plan's settings as they would be stored, AWS's defaults filled in. */
    static void requirePlan(PlanSettings plan) {
        require(CRON.matcher(plan.scheduleExpression()).matches(), "ERROR_RT_0030",
                "Schedule expression is not valid.");
        require(ZoneId.getAvailableZoneIds().contains(plan.scheduleExpressionTimezone()), "ERROR_RT_0028",
                "Invalid schedule expression timezone.");
        require(within(plan.startWindowHours(), 1, MAX_WINDOW_HOURS), "ERROR_RT_0013",
                "Start window hours must be between [1] and [168].");
        RecoveryPointSelection points = plan.recoveryPointSelection();
        requirePresent(points.algorithm() != null, "ERROR_RT_1003",
                "Recovery point selection algorithm cannot be null.");
        requirePresent(filled(points.recoveryPointTypes()), "ERROR_RT_1010",
                "Recovery point types cannot be null or empty.");
        requirePresent(filled(points.includeVaults()), "ERROR_RT_1004",
                "\"IncludeVaults\" list cannot be null or empty.");
        require(points.includeVaults().stream().allMatch(vault -> EVERY.equals(vault) || isArn(vault)),
                "ERROR_RT_0009", "Invalid ARN.");
        require(points.excludeVaults().stream().allMatch(BackupRestoreTestingRules::isArn), "ERROR_RT_0009",
                "Invalid ARN.");
        require(within(points.selectionWindowDays(), 1, MAX_WINDOW_DAYS), "ERROR_RT_0012",
                "Restore testing selection window days must be between [1] and [365].");
    }

    static void requireSelectionNameAndType(String name, String resourceType) {
        require(NAME.matcher(name).matches(), "ERROR_RT_0021", "Invalid restore testing selection name.");
        require(RESOURCE_TYPES.contains(resourceType.toUpperCase(Locale.ROOT)), "ERROR_RT_0022",
                "Invalid resource type. Valid options: " + RESOURCE_TYPES + ".");
    }

    /** Checks a selection's settings as they would be stored, AWS's defaults filled in. */
    static void requireSelection(String resourceType, SelectionSettings selection) {
        if (!isRoleArn(selection.iamRoleArn())) {
            throw BackupRestoreTestingException.accessDenied();
        }
        List<String> arns = selection.protectedResourceArns();
        boolean every = arns.contains(EVERY);
        require(!every || arns.size() == 1, "ERROR_RT_0015", "If using the wildcard selector \"*\" in protected "
                + "resource ARNs, it must be the only value in the list.");
        long invalid = every ? 0 : arns.stream().filter(arn -> !isArn(arn)).count();
        require(invalid == 0, "ERROR_RT_0016", "The selection contains [" + invalid
                + "] invalid protected resource ARN(s) for resource type [" + resourceType + "].");
        List<KeyValue> conditions = new ArrayList<>(selection.protectedResourceConditions().stringEquals());
        conditions.addAll(selection.protectedResourceConditions().stringNotEquals());
        require(every || arns.isEmpty() || conditions.isEmpty(), "ERROR_RT_0018",
                "A selection can have either protected resource ARNs or conditions, not both.");
        require(conditions.stream().allMatch(pair -> pair.key().startsWith(TAG_PREFIX)), "ERROR_RT_0043",
                "A condition key must start with one of the following prefixes: [" + TAG_PREFIX + "]");
        require(within(selection.validationWindowHours(), 0, MAX_WINDOW_HOURS), "ERROR_RT_0019",
                "Validation window hours must be between [0] and [168].");
        // Only EC2's overridable keys are known; the other types' are stored as sent.
        require(!EC2.equalsIgnoreCase(resourceType) || selection.restoreMetadataOverrides().keySet().stream()
                .allMatch(key -> EC2_OVERRIDES.contains(key.toLowerCase(Locale.ROOT))), "ERROR_RT_0031",
                "Restore metadata overrides are invalid: Restore metadata overrides contain an invalid or "
                        + "non-overridable key. Overridable keys: " + EC2_OVERRIDES + ".");
    }

    private static void require(boolean met, String code, String message) {
        if (!met) {
            throw new BackupRestoreTestingException(INVALID, message, code);
        }
    }

    private static void requirePresent(boolean met, String code, String message) {
        if (!met) {
            throw new BackupRestoreTestingException(MISSING, message, code);
        }
    }

    private static boolean filled(List<String> values) {
        return values != null && !values.isEmpty();
    }

    private static boolean within(int value, int min, int max) {
        return value >= min && value <= max;
    }

    private static boolean isArn(String value) {
        if (!AwsArnUtils.isArn(value)) {
            return false;
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(value);
        return !arn.partition().isEmpty() && !arn.service().isEmpty() && !arn.resource().isEmpty();
    }

    private static boolean isRoleArn(String value) {
        if (!isArn(value)) {
            return false;
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(value);
        return AwsArnShapes.isIamRole(arn) && ACCOUNT.matcher(arn.accountId()).matches();
    }
}
