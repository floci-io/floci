package io.floci.aws.services.backup;

import io.floci.aws.services.backup.model.ControlInputParameter;
import io.floci.aws.services.backup.model.ControlScope;
import io.floci.aws.services.backup.model.FrameworkControl;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * The controls an AWS Backup Audit Manager framework may hold, the input parameters each takes, and how AWS checks
 * and stores them, as probed in us-east-1. AWS refuses a parameter the control does not take, checks the values of
 * some parameters, refuses a resource type it does not know, and scopes the controls that report on resources to a
 * default list of resource types when the scope sent names none.
 */
final class BackupControls {

    private static final List<String> ALL_TYPES = List.of("RDS", "S3", "Aurora", "EFS", "EC2", "Storage Gateway",
            "EBS", "DynamoDB", "FSx", "VirtualMachine");
    private static final List<String> RESTORE_TYPES = List.of("RDS", "S3", "Aurora", "EFS", "EC2", "EBS", "DynamoDB",
            "FSx");
    private static final String AIR_GAPPED = "RESOURCES_IN_LOGICALLY_AIR_GAPPED_VAULT";
    private static final Comparator<String> NULLS_FIRST = Comparator.nullsFirst(Comparator.naturalOrder());
    private static final Comparator<ControlInputParameter> PARAMETER_ORDER =
            Comparator.comparing(ControlInputParameter::parameterName, NULLS_FIRST)
                    .thenComparing(ControlInputParameter::parameterValue, NULLS_FIRST);

    /**
     * Each control's parameter names, and the resource types AWS scopes it to when the scope sent names none (null:
     * the scope is stored as sent). The names of the controls whose API page shows no parameters were probed.
     */
    private record Rules(Set<String> parameters, List<String> defaultTypes) {
    }

    private static final Map<String, Rules> CONTROLS = Map.ofEntries(
            Map.entry("BACKUP_RESOURCES_PROTECTED_BY_BACKUP_PLAN", new Rules(Set.of(), ALL_TYPES)),
            Map.entry("BACKUP_PLAN_MIN_FREQUENCY_AND_MIN_RETENTION_CHECK", new Rules(
                    Set.of("requiredRetentionDays", "requiredFrequencyUnit", "requiredFrequencyValue"), null)),
            Map.entry("BACKUP_RECOVERY_POINT_MANUAL_DELETION_DISABLED", new Rules(Set.of("principalArnList"), null)),
            Map.entry("BACKUP_RECOVERY_POINT_ENCRYPTED", new Rules(Set.of(), null)),
            Map.entry("BACKUP_RECOVERY_POINT_MINIMUM_RETENTION_CHECK", new Rules(Set.of("requiredRetentionDays"), null)),
            Map.entry("BACKUP_RESOURCES_PROTECTED_BY_CROSS_REGION", new Rules(Set.of("crossRegionList"), ALL_TYPES)),
            Map.entry("BACKUP_RESOURCES_PROTECTED_BY_CROSS_ACCOUNT", new Rules(Set.of("crossAccountList"), ALL_TYPES)),
            Map.entry("BACKUP_RESOURCES_PROTECTED_BY_BACKUP_VAULT_LOCK", new Rules(
                    Set.of("minRetentionDays", "maxRetentionDays"), ALL_TYPES)),
            Map.entry("BACKUP_LAST_RECOVERY_POINT_CREATED", new Rules(
                    Set.of("recoveryPointAgeUnit", "recoveryPointAgeValue"), ALL_TYPES)),
            Map.entry("RESTORE_TIME_FOR_RESOURCES_MEET_TARGET", new Rules(Set.of("maxRestoreTime"), RESTORE_TYPES)),
            Map.entry(AIR_GAPPED, new Rules(Set.of("recoveryPointAgeValue", "recoveryPointAgeUnit"), null)));

    private BackupControls() {
    }

    /** The controls as AWS stores them, or AWS's refusal of the first one it does not accept. */
    static List<FrameworkControl> validate(List<FrameworkControl> controls) {
        if (controls == null || controls.isEmpty()) {
            throw BackupAuditException.missing("A framework must have at least one control. Create a control.");
        }
        List<FrameworkControl> stored = new ArrayList<>();
        for (FrameworkControl control : controls) {
            String name = control.controlName();
            Rules rules = name == null ? null : CONTROLS.get(name);
            if (rules == null) {
                throw BackupAuditException.invalid("You can't create the framework control " + name
                        + " because it is unsupported.");
            }
            for (ControlInputParameter parameter : control.controlInputParameters()) {
                String parameterName = parameter.parameterName();
                if (parameterName == null || !rules.parameters().contains(parameterName)) {
                    throw BackupAuditException.invalid("Parameter name-value pair must be either both empty or both"
                            + " non-empty in control " + name + ".");
                }
                checkValue(name, parameterName, parameter.parameterValue());
            }
            checkTypes(name, control.controlScope());
            checkNulls(control.controlScope());
            stored.add(new FrameworkControl(List.copyOf(control.controlInputParameters()), name,
                    storedScope(name, rules, control.controlScope())));
        }
        return stored;
    }

    /** The value checks AWS was seen to make, each worded as AWS words it. Other values are not checked. */
    private static void checkValue(String control, String parameter, String value) {
        switch (parameter) {
            case "requiredRetentionDays" -> {
                Long days = integerOrNull(value);
                if (days == null) {
                    throw notAnInteger(control, parameter);
                }
                if (days < 1) {
                    throw BackupAuditException.invalid("Parameter " + parameter + " in control " + control
                            + " must be a positive integer.");
                }
            }
            case "requiredFrequencyValue" -> {
                if (integerOrNull(value) == null) {
                    throw notAnInteger(control, parameter);
                }
            }
            case "requiredFrequencyUnit" -> {
                if (!"hours".equals(value) && !"days".equals(value)) {
                    throw BackupAuditException.invalid("Invalid parameter " + parameter + " in control " + control
                            + ". Received " + (value == null ? "" : value) + " but expected one of [hours, days].");
                }
            }
            // AWS names the parameter where its other refusals name the control.
            case "maxRestoreTime" -> {
                if (integerOrNull(value) == null) {
                    throw BackupAuditException.invalid("Parameter name-value pair must be either both empty or both"
                            + " non-empty in control " + parameter + ".");
                }
            }
            default -> {
                // AWS was not seen checking the values of the other parameters.
            }
        }
    }

    /**
     * AWS refuses a resource type it does not know, letter case included. The known types are the ten that
     * {@code BACKUP_RESOURCES_PROTECTED_BY_BACKUP_PLAN} accepted of every type {@code GetSupportedResourceTypes}
     * answers (probed); that no control accepts another is inferred. AWS also refuses some known types for some
     * controls, which is not checked here.
     */
    private static void checkTypes(String control, ControlScope scope) {
        if (scope == null || scope.complianceResourceTypes() == null) {
            return;
        }
        for (String type : scope.complianceResourceTypes()) {
            if (type == null || !ALL_TYPES.contains(type)) {
                throw BackupAuditException.invalid("Invalid compliance resource type " + type + " in control "
                        + control + ".");
            }
        }
    }

    /**
     * AWS refuses a null resource id with this message (probed). It failed with an internal error on a tag with a
     * null value, which Floci refuses the same way.
     */
    private static void checkNulls(ControlScope scope) {
        if (scope == null) {
            return;
        }
        boolean nullId = scope.complianceResourceIds() != null
                && scope.complianceResourceIds().stream().anyMatch(Objects::isNull);
        boolean nullTag = scope.tags() != null && scope.tags().values().stream().anyMatch(Objects::isNull);
        if (nullId || nullTag) {
            throw BackupAuditException.invalid("Invalid control scope " + describe(scope) + ". The control scope can"
                    + " include one or more resource types, a single tag key/value pair, or a combination of one"
                    + " resource type and one resource ID. Choose a valid control scope.");
        }
    }

    private static ControlScope storedScope(String control, Rules rules, ControlScope scope) {
        if (AIR_GAPPED.equals(control) && (scope == null || scope.complianceResourceTypes() == null
                || scope.complianceResourceTypes().isEmpty())) {
            throw BackupAuditException.invalid("Invalid control scope " + describe(scope) + ". The control scope must"
                    + " include one or more resource types with or without a single tag key/value pair, or a"
                    + " combination of one resource type and one resource ID. Choose a valid control scope.");
        }
        if (rules.defaultTypes() == null || (scope != null && scope.complianceResourceTypes() != null)) {
            return scope;
        }
        return scope == null ? new ControlScope(null, rules.defaultTypes(), null)
                : new ControlScope(scope.complianceResourceIds(), rules.defaultTypes(), scope.tags());
    }

    /** A scope as AWS prints it in a refusal: the fields of its model class, in their order. */
    private static String describe(ControlScope scope) {
        return scope == null ? "null" : "ControlScope(complianceResourceIds=" + scope.complianceResourceIds()
                + ", complianceResourceTypes=" + scope.complianceResourceTypes() + ", tags=" + scope.tags() + ")";
    }

    /**
     * Whether two frameworks hold the same controls, which AWS refuses in a second framework. The order of the
     * controls and of a scope's resource types is not significant (probed); neither is the order of a control's
     * parameters or of a scope's resource ids (inferred). Tags compare as a map, key by key.
     */
    static boolean sameControls(List<FrameworkControl> left, List<FrameworkControl> right) {
        return counts(left).equals(counts(right));
    }

    /** A control as two frameworks are compared: what it holds, each collection whose order does not count sorted. */
    private record Canonical(String name, List<ControlInputParameter> parameters, boolean scoped, List<String> ids,
                             List<String> types, Map<String, String> tags) {
    }

    private static Map<Canonical, Long> counts(List<FrameworkControl> controls) {
        return controls.stream()
                .map(BackupControls::canonical)
                .collect(Collectors.groupingBy(Function.identity(), Collectors.counting()));
    }

    private static Canonical canonical(FrameworkControl control) {
        ControlScope scope = control.controlScope();
        List<ControlInputParameter> parameters = control.controlInputParameters().stream()
                .sorted(PARAMETER_ORDER)
                .toList();
        if (scope == null) {
            return new Canonical(control.controlName(), parameters, false, null, null, null);
        }
        return new Canonical(control.controlName(), parameters, true, sorted(scope.complianceResourceIds()),
                sorted(scope.complianceResourceTypes()), scope.tags() == null ? null : new HashMap<>(scope.tags()));
    }

    private static List<String> sorted(List<String> values) {
        return values == null ? null : values.stream().sorted(NULLS_FIRST).toList();
    }

    private static BackupAuditException notAnInteger(String control, String parameter) {
        return BackupAuditException.invalid("Parameter " + parameter + " in control " + control + " must be an integer.");
    }

    private static Long integerOrNull(String value) {
        if (value == null || value.isEmpty()) {
            return null;
        }
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException expected) {
            // Not an integer: the caller refuses the value with AWS's message.
            return null;
        }
    }
}
