package io.floci.aws.services.backup;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.backup.model.ControlInputParameter;
import io.floci.aws.services.backup.model.ControlScope;
import io.floci.aws.services.backup.model.Framework;
import io.floci.aws.services.backup.model.FrameworkControl;
import io.floci.aws.services.backup.model.ReportDeliveryChannel;
import io.floci.aws.services.backup.model.ReportPlan;
import io.floci.aws.services.backup.model.ReportSetting;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.ManualClock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class BackupAuditServiceTest {

    private static final String ACCOUNT = "741677900021";
    private static final String REGION = "eu-west-2";
    private static final String BUCKET = "reports-bucket";
    private static final String FRAMEWORK_ARN =
            "arn:aws:backup:eu-west-2:741677900021:framework:other-00000000-0000-0000-0000-000000000000";

    private static final List<String> ALL_TYPES = List.of("RDS", "S3", "Aurora", "EFS", "EC2", "Storage Gateway", "EBS",
            "DynamoDB", "FSx", "VirtualMachine");

    private final ManualClock clock = new ManualClock(Instant.parse("2026-12-01T10:00:00.123Z"));
    private final BackupAuditService service = new BackupAuditService(new InMemoryStorageFactory(ACCOUNT),
            new RegionResolver(REGION, ACCOUNT), clock);

    // ── Frameworks ─────────────────────────────────────────────────────────────

    @Test
    void createFrameworkMintsArnFromNameAndStoresControlsAsSent() {
        ControlScope scope = new ControlScope(null, null, Map.of("team", "a"));
        Framework created = service.createFramework("audit_1", "desc", List.of(
                control("BACKUP_RECOVERY_POINT_ENCRYPTED"),
                new FrameworkControl(List.of(param("requiredRetentionDays", "35")),
                        "BACKUP_RECOVERY_POINT_MINIMUM_RETENTION_CHECK", scope)), Map.of("env", "test"), null, REGION);

        assertTrue(created.getFrameworkArn().matches(
                "arn:aws:backup:eu-west-2:741677900021:framework:audit_1-[0-9a-f-]{36}"), created.getFrameworkArn());
        Framework described = service.describeFramework("audit_1", REGION);
        assertEquals("desc", described.getFrameworkDescription());
        assertEquals(clock.millis(), described.getCreationTimeMillis());
        FrameworkControl encrypted = described.getFrameworkControls().get(0);
        assertEquals(List.of(), encrypted.controlInputParameters());
        assertNull(encrypted.controlScope());
        assertEquals(scope, described.getFrameworkControls().get(1).controlScope());
        assertEquals(Map.of("env", "test"), service.listTags(created.getFrameworkArn()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"BACKUP_RESOURCES_PROTECTED_BY_BACKUP_PLAN", "BACKUP_RESOURCES_PROTECTED_BY_BACKUP_VAULT_LOCK",
            "BACKUP_LAST_RECOVERY_POINT_CREATED", "BACKUP_RESOURCES_PROTECTED_BY_CROSS_REGION",
            "BACKUP_RESOURCES_PROTECTED_BY_CROSS_ACCOUNT"})
    void resourceControlsSentWithoutScopeAreScopedToEveryResourceType(String controlName) {
        service.createFramework("scoped", null, List.of(control(controlName)), Map.of(), null, REGION);

        assertEquals(new ControlScope(null, ALL_TYPES, null), firstScope("scoped"));
    }

    @Test
    void restoreTimeControlSentWithoutScopeIsScopedToTheRestorableTypes() {
        service.createFramework("scoped", null, List.of(control("RESTORE_TIME_FOR_RESOURCES_MEET_TARGET")),
                Map.of(), null, REGION);

        assertEquals(new ControlScope(null, List.of("RDS", "S3", "Aurora", "EFS", "EC2", "EBS", "DynamoDB", "FSx"),
                null), firstScope("scoped"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"BACKUP_RECOVERY_POINT_ENCRYPTED", "BACKUP_RECOVERY_POINT_MINIMUM_RETENTION_CHECK",
            "BACKUP_RECOVERY_POINT_MANUAL_DELETION_DISABLED", "BACKUP_PLAN_MIN_FREQUENCY_AND_MIN_RETENTION_CHECK"})
    void recoveryPointAndPlanControlsSentWithoutScopeHaveNone(String controlName) {
        service.createFramework("unscoped", null, List.of(control(controlName)), Map.of(), null, REGION);

        assertNull(firstScope("unscoped"));
    }

    @Test
    void scopeThatNamesNoTypesGetsTheDefaultTypesAndKeepsTheRest() {
        service.createFramework("tags", null, List.of(new FrameworkControl(List.of(),
                "BACKUP_RESOURCES_PROTECTED_BY_BACKUP_PLAN", new ControlScope(null, null, Map.of("k", "v")))),
                Map.of(), null, REGION);
        service.createFramework("typed", null, List.of(new FrameworkControl(List.of(),
                "BACKUP_RESOURCES_PROTECTED_BY_CROSS_REGION", new ControlScope(List.of("vol-1"), List.of("EBS"), null))),
                Map.of(), null, REGION);

        assertEquals(new ControlScope(null, ALL_TYPES, Map.of("k", "v")), firstScope("tags"));
        assertEquals(new ControlScope(List.of("vol-1"), List.of("EBS"), null), firstScope("typed"));
    }

    @Test
    void airGappedVaultControlNeedsAScope() {
        assertRefused("InvalidParameterValueException", "Invalid control scope null. The control scope must include"
                        + " one or more resource types with or without a single tag key/value pair, or a combination of"
                        + " one resource type and one resource ID. Choose a valid control scope.",
                () -> createWith("RESOURCES_IN_LOGICALLY_AIR_GAPPED_VAULT", param("recoveryPointAgeValue", "10")));
        ControlScope scope = new ControlScope(null, List.of("EBS"), null);
        service.createFramework("air", null, List.of(new FrameworkControl(List.of(param("recoveryPointAgeValue", "10"),
                param("recoveryPointAgeUnit", "days")), "RESOURCES_IN_LOGICALLY_AIR_GAPPED_VAULT", scope)),
                Map.of(), null, REGION);
        assertEquals(scope, firstScope("air"));
    }

    @Test
    void frameworkNameIsRequired() {
        assertRefused("MissingParameterValueException", "A framework name is required.",
                () -> service.createFramework(null, null, List.of(control("BACKUP_RECOVERY_POINT_ENCRYPTED")),
                        Map.of(), null, REGION));
        assertRefused("MissingParameterValueException", "A framework name is required.",
                () -> service.createFramework("", null, List.of(control("BACKUP_RECOVERY_POINT_ENCRYPTED")),
                        Map.of(), null, REGION));
    }

    @ParameterizedTest
    @ValueSource(strings = {"1starts_with_digit", "has-dash", "_leading_underscore", "has space"})
    void frameworkNameMustStartWithALetterAndHoldOnlyLettersDigitsAndUnderscores(String name) {
        assertRefused("InvalidParameterValueException", "Invalid framework name " + name + ". Framework names must be"
                        + " between 1 and 256 characters, start with a letter (A-Z and a-z), and consist only of"
                        + " letters, numbers (0-9), and underscores (_). Type a valid framework name.",
                () -> service.createFramework(name, null, List.of(control("BACKUP_RECOVERY_POINT_ENCRYPTED")),
                        Map.of(), null, REGION));
    }

    @Test
    void frameworkNameLongerThanTheDocumented256IsAcceptedAsAwsAcceptsIt() {
        String name = "a" + "b".repeat(256);
        assertEquals(name, service.createFramework(name, null, List.of(control("BACKUP_RECOVERY_POINT_ENCRYPTED")),
                Map.of(), null, REGION).getFrameworkName());
    }

    @Test
    void frameworkNeedsAtLeastOneControl() {
        String message = "A framework must have at least one control. Create a control.";
        assertRefused("MissingParameterValueException", message,
                () -> service.createFramework("fw", null, null, Map.of(), null, REGION));
        assertRefused("MissingParameterValueException", message,
                () -> service.createFramework("fw", null, List.of(), Map.of(), null, REGION));
    }

    @Test
    void unknownControlIsRefused() {
        assertRefused("InvalidParameterValueException",
                "You can't create the framework control NOT_A_CONTROL because it is unsupported.",
                () -> service.createFramework("fw", null, List.of(control("NOT_A_CONTROL")), Map.of(), null, REGION));
    }

    @Test
    void parameterWithAnEmptyOrUnknownNameIsRefused() {
        String retention = "BACKUP_RECOVERY_POINT_MINIMUM_RETENTION_CHECK";
        String pair = "Parameter name-value pair must be either both empty or both non-empty in control ";
        assertRefused("InvalidParameterValueException", pair + retention + ".",
                () -> createWith(retention, param("", "35")));
        assertRefused("InvalidParameterValueException", pair + retention + ".",
                () -> createWith(retention, param("", "")));
        assertRefused("InvalidParameterValueException", pair + retention + ".",
                () -> createWith(retention, param("nope", "1")));
        assertRefused("InvalidParameterValueException", pair + "BACKUP_RECOVERY_POINT_ENCRYPTED.",
                () -> createWith("BACKUP_RECOVERY_POINT_ENCRYPTED", param("nope", "1")));
    }

    @Test
    void retentionDaysMustBeAPositiveInteger() {
        String control = "BACKUP_RECOVERY_POINT_MINIMUM_RETENTION_CHECK";
        String notInteger = "Parameter requiredRetentionDays in control " + control + " must be an integer.";
        assertRefused("InvalidParameterValueException", notInteger,
                () -> createWith(control, param("requiredRetentionDays", "")));
        assertRefused("InvalidParameterValueException", notInteger,
                () -> createWith(control, param("requiredRetentionDays", "abc")));
        assertRefused("InvalidParameterValueException",
                "Parameter requiredRetentionDays in control " + control + " must be a positive integer.",
                () -> createWith(control, param("requiredRetentionDays", "-1")));
    }

    @Test
    void frequencyMustBeAnIntegerOfHoursOrDays() {
        String control = "BACKUP_PLAN_MIN_FREQUENCY_AND_MIN_RETENTION_CHECK";
        assertRefused("InvalidParameterValueException",
                "Parameter requiredFrequencyValue in control " + control + " must be an integer.",
                () -> createWith(control, param("requiredFrequencyValue", "abc")));
        assertRefused("InvalidParameterValueException", "Invalid parameter requiredFrequencyUnit in control " + control
                        + ". Received weeks but expected one of [hours, days].",
                () -> createWith(control, param("requiredFrequencyUnit", "weeks")));
        assertRefused("InvalidParameterValueException", "Invalid parameter requiredFrequencyUnit in control " + control
                        + ". Received  but expected one of [hours, days].",
                () -> createWith(control, param("requiredFrequencyUnit", "")));
    }

    @Test
    void restoreTimeMustBeAnIntegerAndAwsNamesTheParameterAsTheControl() {
        assertRefused("InvalidParameterValueException",
                "Parameter name-value pair must be either both empty or both non-empty in control maxRestoreTime.",
                () -> createWith("RESTORE_TIME_FOR_RESOURCES_MEET_TARGET", param("maxRestoreTime", "abc")));
    }

    @Test
    void everyProbedParameterIsAccepted() {
        createWith("BACKUP_PLAN_MIN_FREQUENCY_AND_MIN_RETENTION_CHECK", param("requiredFrequencyUnit", "hours"),
                param("requiredRetentionDays", "35"), param("requiredFrequencyValue", "24"));
        createWith("BACKUP_RECOVERY_POINT_MANUAL_DELETION_DISABLED", param("principalArnList", "arn:aws:iam::1:role/a"));
        createWith("BACKUP_RESOURCES_PROTECTED_BY_BACKUP_VAULT_LOCK", param("minRetentionDays", "1"),
                param("maxRetentionDays", "36500"));
        createWith("BACKUP_LAST_RECOVERY_POINT_CREATED", param("recoveryPointAgeUnit", "days"),
                param("recoveryPointAgeValue", "1"));
        createWith("BACKUP_RESOURCES_PROTECTED_BY_CROSS_REGION", param("crossRegionList", "us-west-2"));
        createWith("BACKUP_RESOURCES_PROTECTED_BY_CROSS_ACCOUNT", param("crossAccountList", "111122223333"));
        createWith("RESTORE_TIME_FOR_RESOURCES_MEET_TARGET", param("maxRestoreTime", "720"));
        createWith("BACKUP_RECOVERY_POINT_MINIMUM_RETENTION_CHECK", param("requiredRetentionDays", "35"),
                param("requiredRetentionDays", "36"));
        assertEquals(8, service.listFrameworks(null, null, REGION).items().size());
        assertEquals(2, service.describeFramework("fw_backup_recovery_point_minimum_retention_check", REGION)
                .getFrameworkControls().getFirst().controlInputParameters().size());
    }

    @Test
    void secondFrameworkWithTheSameNameIsRefused() {
        service.createFramework("fw", null, List.of(control("BACKUP_RECOVERY_POINT_ENCRYPTED")), Map.of(), null, REGION);

        assertRefused("AlreadyExistsException", exists("fw"), () -> service.createFramework("fw", null,
                List.of(control("BACKUP_RESOURCES_PROTECTED_BY_BACKUP_PLAN")), Map.of(), null, REGION));
    }

    @Test
    void secondFrameworkWithTheSameControlsInAnyOrderIsRefused() {
        service.createFramework("fw", null, List.of(control("BACKUP_RECOVERY_POINT_ENCRYPTED"),
                control("BACKUP_RESOURCES_PROTECTED_BY_BACKUP_PLAN")), Map.of(), null, REGION);

        assertRefused("AlreadyExistsException", exists("twin"), () -> service.createFramework("twin", "other",
                List.of(control("BACKUP_RESOURCES_PROTECTED_BY_BACKUP_PLAN"), control("BACKUP_RECOVERY_POINT_ENCRYPTED")),
                Map.of(), null, REGION));
    }

    @Test
    void sameControlsInAnotherRegionAreAccepted() {
        service.createFramework("fw", null, List.of(control("BACKUP_RECOVERY_POINT_ENCRYPTED")), Map.of(), null, REGION);

        assertNotNull(service.createFramework("fw", null, List.of(control("BACKUP_RECOVERY_POINT_ENCRYPTED")),
                Map.of(), null, "us-east-1"));
    }

    @Test
    void repeatedIdempotencyTokenAnswersTheExistingFramework() {
        Framework first = service.createFramework("fw", null, List.of(control("BACKUP_RECOVERY_POINT_ENCRYPTED")),
                Map.of(), "tok-1", REGION);

        Framework again = service.createFramework("fw", null, List.of(control("BACKUP_RECOVERY_POINT_ENCRYPTED")),
                Map.of(), "tok-1", REGION);
        assertEquals(first.getFrameworkArn(), again.getFrameworkArn());
        assertEquals(1, service.listFrameworks(null, null, REGION).items().size());
    }

    @Test
    void repeatedIdempotencyTokenWithAnotherRequestIsRefused() {
        service.createFramework("fw", null, List.of(control("BACKUP_RECOVERY_POINT_ENCRYPTED")), Map.of(), "tok-1", REGION);

        assertRefused("AlreadyExistsException", exists("other"), () -> service.createFramework("other", null,
                List.of(control("BACKUP_RESOURCES_PROTECTED_BY_BACKUP_PLAN")), Map.of(), "tok-1", REGION));
    }

    @Test
    void updateKeepsWhatItDoesNotSend() {
        service.createFramework("fw", "kept", List.of(control("BACKUP_RECOVERY_POINT_ENCRYPTED")), Map.of(), null, REGION);

        service.updateFramework("fw", null, List.of(control("BACKUP_RESOURCES_PROTECTED_BY_BACKUP_PLAN")), REGION);
        Framework afterControls = service.describeFramework("fw", REGION);
        assertEquals("kept", afterControls.getFrameworkDescription());
        assertEquals("BACKUP_RESOURCES_PROTECTED_BY_BACKUP_PLAN",
                afterControls.getFrameworkControls().getFirst().controlName());

        service.updateFramework("fw", "changed", null, REGION);
        Framework afterDescription = service.describeFramework("fw", REGION);
        assertEquals("changed", afterDescription.getFrameworkDescription());
        assertEquals("BACKUP_RESOURCES_PROTECTED_BY_BACKUP_PLAN",
                afterDescription.getFrameworkControls().getFirst().controlName());
    }

    @Test
    void updateValidatesControlsAndRefusesAnotherFrameworksControls() {
        service.createFramework("fw", null, List.of(control("BACKUP_RECOVERY_POINT_ENCRYPTED")), Map.of(), null, REGION);
        service.createFramework("two", null, List.of(control("BACKUP_RESOURCES_PROTECTED_BY_BACKUP_PLAN")),
                Map.of(), null, REGION);

        assertRefused("MissingParameterValueException", "A framework must have at least one control. Create a control.",
                () -> service.updateFramework("two", null, List.of(), REGION));
        assertRefused("InvalidParameterValueException",
                "You can't create the framework control NOT_A_CONTROL because it is unsupported.",
                () -> service.updateFramework("two", null, List.of(control("NOT_A_CONTROL")), REGION));
        assertRefused("AlreadyExistsException", exists("two"),
                () -> service.updateFramework("two", null, List.of(control("BACKUP_RECOVERY_POINT_ENCRYPTED")), REGION));
        assertDoesNotThrow(() -> service.updateFramework("two", "same controls as before",
                List.of(control("BACKUP_RESOURCES_PROTECTED_BY_BACKUP_PLAN")), REGION));
    }

    @Test
    void missingFrameworkIsNotFound() {
        String message = "Framework nope not found in account " + ACCOUNT + ".";
        assertRefused("ResourceNotFoundException", message, () -> service.describeFramework("nope", REGION));
        assertRefused("ResourceNotFoundException", message, () -> service.updateFramework("nope", "d", null, REGION));
        assertRefused("ResourceNotFoundException", message, () -> service.deleteFramework("nope", REGION));
    }

    @Test
    void deletedFrameworkIsGoneAndItsNameAndControlsAreFreeAgain() {
        service.createFramework("fw", null, List.of(control("BACKUP_RECOVERY_POINT_ENCRYPTED")), Map.of(), null, REGION);
        service.deleteFramework("fw", REGION);

        assertRefused("ResourceNotFoundException", "Framework fw not found in account " + ACCOUNT + ".",
                () -> service.describeFramework("fw", REGION));
        assertNotNull(service.createFramework("fw", null, List.of(control("BACKUP_RECOVERY_POINT_ENCRYPTED")),
                Map.of(), null, REGION));
    }

    @Test
    void listFrameworksPagesInNameOrder() {
        service.createFramework("c_fw", null, List.of(control("BACKUP_RECOVERY_POINT_ENCRYPTED")), Map.of(), null, REGION);
        service.createFramework("a_fw", null, List.of(control("BACKUP_RESOURCES_PROTECTED_BY_BACKUP_PLAN")),
                Map.of(), null, REGION);
        service.createFramework("b_fw", null, List.of(control("BACKUP_RESOURCES_PROTECTED_BY_BACKUP_VAULT_LOCK")),
                Map.of(), null, REGION);

        PaginatedResult<Framework> first = service.listFrameworks(2, null, REGION);
        assertEquals(List.of("a_fw", "b_fw"), first.items().stream().map(Framework::getFrameworkName).toList());
        assertNotNull(first.nextToken());
        PaginatedResult<Framework> second = service.listFrameworks(2, first.nextToken(), REGION);
        assertEquals(List.of("c_fw"), second.items().stream().map(Framework::getFrameworkName).toList());
        assertNull(second.nextToken());
        assertEquals(List.of(), service.listFrameworks(null, null, "us-east-1").items());
    }

    @Test
    void listFrameworksRefusesABadPageSizeOrToken() {
        assertRefused("ValidationException", "1 validation error detected: Value '0' at 'maxResults' failed to satisfy"
                + " constraint: Member must have value greater than or equal to 1",
                () -> service.listFrameworks(0, null, REGION));
        assertRefused("ValidationException", "1 validation error detected: Value '1001' at 'maxResults' failed to"
                + " satisfy constraint: Member must have value less than or equal to 1000",
                () -> service.listFrameworks(1001, null, REGION));
        assertRefused("InvalidParameterValueException", "Malformed Next Token",
                () -> service.listFrameworks(null, "garbage", REGION));
    }

    // ── Report plans ───────────────────────────────────────────────────────────

    @Test
    void createReportPlanFillsAwsDefaults() {
        ReportPlan created = service.createReportPlan("plan_1", null, channel(null, null),
                setting("BACKUP_JOB_REPORT", null), Map.of("env", "test"), null, REGION);

        assertTrue(created.getReportPlanArn().matches(
                "arn:aws:backup:eu-west-2:741677900021:report-plan:plan_1-[0-9a-f-]{36}"), created.getReportPlanArn());
        ReportPlan described = service.describeReportPlan("plan_1", REGION);
        assertEquals(new ReportDeliveryChannel(List.of("CSV"), BUCKET, null), described.getReportDeliveryChannel());
        assertEquals(new ReportSetting("BACKUP_JOB_REPORT", List.of(), List.of(), List.of(), List.of()),
                described.getReportSetting());
        assertEquals(clock.millis(), described.getCreationTimeMillis());
        assertEquals(Map.of("env", "test"), service.listTags(created.getReportPlanArn()));
    }

    @Test
    void emptyFormatsTakeTheDefault() {
        service.createReportPlan("plan", null, channel(List.of(), "prefix"), setting("COPY_JOB_REPORT", null),
                Map.of(), null, REGION);

        assertEquals(new ReportDeliveryChannel(List.of("CSV"), BUCKET, "prefix"),
                service.describeReportPlan("plan", REGION).getReportDeliveryChannel());
    }

    @Test
    void complianceReportKeepsItsFrameworkArns() {
        service.createReportPlan("plan", null, channel(List.of("JSON", "CSV"), null),
                setting("CONTROL_COMPLIANCE_REPORT", List.of(FRAMEWORK_ARN)), Map.of(), null, REGION);

        assertEquals(List.of(FRAMEWORK_ARN), service.describeReportPlan("plan", REGION).getReportSetting().frameworkArns());
    }

    @Test
    void reportPlanRefusesMissingMembers() {
        assertRefused("MissingParameterValueException", "A report plan name is required.",
                () -> service.createReportPlan(null, null, channel(null, null), setting("BACKUP_JOB_REPORT", null),
                        Map.of(), null, REGION));
        assertRefused("MissingParameterValueException", "A report delivery channel is required.",
                () -> service.createReportPlan("plan", null, null, setting("BACKUP_JOB_REPORT", null),
                        Map.of(), null, REGION));
        assertRefused("MissingParameterValueException", "A report setting is required.",
                () -> service.createReportPlan("plan", null, channel(null, null), null, Map.of(), null, REGION));
        assertRefused("MissingParameterValueException", "A report template is required.",
                () -> service.createReportPlan("plan", null, channel(null, null), setting(null, null),
                        Map.of(), null, REGION));
        assertRefused("MissingParameterValueException", "An S3 bucket name is required.",
                () -> service.createReportPlan("plan", null, new ReportDeliveryChannel(List.of("CSV"), null, null),
                        setting("BACKUP_JOB_REPORT", null), Map.of(), null, REGION));
    }

    @Test
    void reportPlanNameFollowsTheFrameworkGrammar() {
        assertRefused("InvalidParameterValueException", "Invalid report plan name bad-name. Report plan names must be"
                        + " between 1 and 256 characters, start with a letter (A-Z and a-z), and consist only of letters,"
                        + " numbers (0-9), and underscores (_). Type a valid report plan name.",
                () -> service.createReportPlan("bad-name", null, channel(null, null), setting("BACKUP_JOB_REPORT", null),
                        Map.of(), null, REGION));
    }

    @Test
    void reportPlanRefusesAnUnknownTemplateFormatOrRegion() {
        assertRefused("InvalidParameterValueException", "Invalid report template NOT_A_TEMPLATE. Supported report"
                        + " templates are RESOURCE_COMPLIANCE_REPORT, CONTROL_COMPLIANCE_REPORT, BACKUP_JOB_REPORT,"
                        + " COPY_JOB_REPORT, RESTORE_JOB_REPORT, RECOVERY_POINTS_REPORT, SCAN_JOB_REPORT. Type a valid"
                        + " report template.",
                () -> service.createReportPlan("plan", null, channel(null, null), setting("NOT_A_TEMPLATE", null),
                        Map.of(), null, REGION));
        assertRefused("InvalidParameterValueException",
                "Invalid delivery format XML. Choose one or both of the valid formats, JSON and/or CSV.",
                () -> service.createReportPlan("plan", null, channel(List.of("CSV", "XML"), null),
                        setting("BACKUP_JOB_REPORT", null), Map.of(), null, REGION));
        assertRefused("InvalidParameterValueException", "Invalid parameter Regions in this request.",
                () -> service.createReportPlan("plan", null, channel(null, null),
                        new ReportSetting("BACKUP_JOB_REPORT", null, null, null, List.of("us-east-1", "mars-1")),
                        Map.of(), null, REGION));
    }

    @Test
    void complianceTemplateNeedsFrameworkArns() {
        String required = "A collection of framework ARNs is required.";
        assertRefused("InvalidParameterValueException", required,
                () -> service.createReportPlan("plan", null, channel(null, null),
                        setting("RESOURCE_COMPLIANCE_REPORT", null), Map.of(), null, REGION));
        assertRefused("InvalidParameterValueException", required,
                () -> service.createReportPlan("plan", null, channel(null, null),
                        setting("CONTROL_COMPLIANCE_REPORT", List.of()), Map.of(), null, REGION));
    }

    @ParameterizedTest
    @ValueSource(strings = {"not-an-arn", "arn:aws:s3:::some-bucket",
            "arn:aws:backup:eu-west-2:741677900021:report-plan:p-00000000-0000-0000-0000-000000000000"})
    void complianceTemplateRefusesAValueThatIsNotAFrameworkArn(String value) {
        assertRefused("InvalidParameterValueException",
                "Invalid framework ARN " + value + ". Make sure framework ARN is valid and try again.",
                () -> service.createReportPlan("plan", null, channel(null, null),
                        setting("RESOURCE_COMPLIANCE_REPORT", List.of(FRAMEWORK_ARN, value)), Map.of(), null, REGION));
    }

    @Test
    void jobTemplateRefusesFrameworkArns() {
        String second = FRAMEWORK_ARN.replace("other-", "second-");
        assertRefused("InvalidParameterValueException", "Invalid report coverage [" + FRAMEWORK_ARN + ", " + second
                        + "] for selected template COPY_JOB_REPORT. Remove it and try again.",
                () -> service.createReportPlan("plan", null, channel(null, null),
                        setting("COPY_JOB_REPORT", List.of(FRAMEWORK_ARN, second)), Map.of(), null, REGION));
    }

    @Test
    void secondReportPlanWithTheSameNameIsRefused() {
        service.createReportPlan("plan", null, channel(null, null), setting("BACKUP_JOB_REPORT", null),
                Map.of(), null, REGION);

        assertRefused("AlreadyExistsException", "Report plan with name plan already exists in account " + ACCOUNT + " .",
                () -> service.createReportPlan("plan", null, channel(null, null), setting("COPY_JOB_REPORT", null),
                        Map.of(), null, REGION));
    }

    @Test
    void repeatedReportPlanIdempotencyToken() {
        ReportPlan first = service.createReportPlan("plan", null, channel(null, null),
                setting("BACKUP_JOB_REPORT", null), Map.of(), "tok-1", REGION);

        assertEquals(first.getReportPlanArn(), service.createReportPlan("plan", null, channel(null, null),
                setting("BACKUP_JOB_REPORT", null), Map.of(), "tok-1", REGION).getReportPlanArn());
        assertRefused("InvalidParameterValueException", "Idempotent token tok-1 has already been used in account "
                        + ACCOUNT + ". Use a unique idempotent token.",
                () -> service.createReportPlan("other", null, channel(null, null), setting("BACKUP_JOB_REPORT", null),
                        Map.of(), "tok-1", REGION));
    }

    @Test
    void updateReplacesWhatItSendsWholeAndKeepsTheRest() {
        service.createReportPlan("plan", "kept", channel(List.of("JSON"), "prefix"),
                new ReportSetting("BACKUP_JOB_REPORT", null, null, null, List.of("us-east-1")), Map.of(), null, REGION);

        service.updateReportPlan("plan", null, new ReportDeliveryChannel(List.of("CSV"), "other-bucket", null),
                null, REGION);
        ReportPlan afterChannel = service.describeReportPlan("plan", REGION);
        assertEquals("kept", afterChannel.getReportPlanDescription());
        assertEquals(new ReportDeliveryChannel(List.of("CSV"), "other-bucket", null),
                afterChannel.getReportDeliveryChannel());
        assertEquals(List.of("us-east-1"), afterChannel.getReportSetting().regions());

        service.updateReportPlan("plan", "changed", null, setting("BACKUP_JOB_REPORT", null), REGION);
        ReportPlan afterSetting = service.describeReportPlan("plan", REGION);
        assertEquals("changed", afterSetting.getReportPlanDescription());
        assertEquals(List.of(), afterSetting.getReportSetting().regions());
        assertEquals("other-bucket", afterSetting.getReportDeliveryChannel().s3BucketName());

        service.updateReportPlan("plan", null, null, null, REGION);
        assertEquals("changed", service.describeReportPlan("plan", REGION).getReportPlanDescription());
    }

    @Test
    void updateRefusesATemplateChangeAndValidatesWhatItSends() {
        service.createReportPlan("plan", null, channel(null, null), setting("BACKUP_JOB_REPORT", null),
                Map.of(), null, REGION);

        assertRefused("InvalidParameterValueException", "A report plan template cannot be updated",
                () -> service.updateReportPlan("plan", null, null, setting("RESTORE_JOB_REPORT", null), REGION));
        assertRefused("InvalidParameterValueException",
                "Invalid delivery format XML. Choose one or both of the valid formats, JSON and/or CSV.",
                () -> service.updateReportPlan("plan", null, channel(List.of("XML"), null), null, REGION));
        assertRefused("MissingParameterValueException", "An S3 bucket name is required.",
                () -> service.updateReportPlan("plan", null, new ReportDeliveryChannel(null, null, null), null, REGION));
        assertRefused("InvalidParameterValueException", "Invalid parameter Regions in this request.",
                () -> service.updateReportPlan("plan", null, null,
                        new ReportSetting("BACKUP_JOB_REPORT", null, null, null, List.of("mars-1")), REGION));
        assertEquals(new ReportDeliveryChannel(List.of("CSV"), BUCKET, null),
                service.describeReportPlan("plan", REGION).getReportDeliveryChannel());
    }

    @Test
    void missingReportPlanIsNotFound() {
        String message = "Report plan nope not found in account " + ACCOUNT + ".";
        assertRefused("ResourceNotFoundException", message, () -> service.describeReportPlan("nope", REGION));
        assertRefused("ResourceNotFoundException", message,
                () -> service.updateReportPlan("nope", "d", null, null, REGION));
        assertRefused("ResourceNotFoundException", message, () -> service.deleteReportPlan("nope", REGION));
    }

    @Test
    void deletedReportPlanIsGone() {
        service.createReportPlan("plan", null, channel(null, null), setting("BACKUP_JOB_REPORT", null),
                Map.of(), null, REGION);
        service.deleteReportPlan("plan", REGION);

        assertRefused("ResourceNotFoundException", "Report plan plan not found in account " + ACCOUNT + ".",
                () -> service.describeReportPlan("plan", REGION));
    }

    @Test
    void listReportPlansPagesInNameOrderAndRefusesABadPageSizeOrToken() {
        for (String name : List.of("b_plan", "a_plan")) {
            service.createReportPlan(name, null, channel(null, null), setting("BACKUP_JOB_REPORT", null),
                    Map.of(), null, REGION);
        }
        PaginatedResult<ReportPlan> first = service.listReportPlans(1, null, REGION);
        assertEquals("a_plan", first.items().getFirst().getReportPlanName());
        assertEquals("b_plan", service.listReportPlans(1, first.nextToken(), REGION).items().getFirst().getReportPlanName());

        for (int size : new int[] {0, 1001}) {
            assertRefused("InvalidParameterValueException", "Invalid max results " + size
                            + ". Max results must be between 1 and 1,000 (inclusive). Choose a valid max results.",
                    () -> service.listReportPlans(size, null, REGION));
        }
        assertRefused("InvalidParameterValueException", "Malformed Next Token",
                () -> service.listReportPlans(null, "garbage", REGION));
    }

    // ── Tags ───────────────────────────────────────────────────────────────────

    @Test
    void frameworkAndReportPlanTagsCanBeAddedAndRemoved() {
        String frameworkArn = service.createFramework("fw", null, List.of(control("BACKUP_RECOVERY_POINT_ENCRYPTED")),
                Map.of("env", "test"), null, REGION).getFrameworkArn();
        String planArn = service.createReportPlan("plan", null, channel(null, null),
                setting("BACKUP_JOB_REPORT", null), Map.of("env", "test"), null, REGION).getReportPlanArn();

        for (String arn : List.of(frameworkArn, planArn)) {
            assertTrue(BackupAuditService.isAuditArn(arn));
            service.tagResource(arn, Map.of("added", "yes"));
            service.untagResource(arn, List.of("env", "absent"));
            assertEquals(Map.of("added", "yes"), service.listTags(arn));
            assertEquals(Map.of("added", "yes"), service.storedTags(arn));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "arn:aws:backup:eu-west-2:741677900021:framework:nope-00000000-0000-0000-0000-000000000000",
            "arn:aws:backup:eu-west-2:741677900021:report-plan:nope-00000000-0000-0000-0000-000000000000"})
    void tagsOfAnArnThatNamesNothingAreNotFound(String arn) {
        for (Executable call : List.<Executable>of(() -> service.listTags(arn),
                () -> service.tagResource(arn, Map.of("k", "v")), () -> service.untagResource(arn, List.of("k")))) {
            BackupAuditException refused = assertThrows(BackupAuditException.class, call);
            assertEquals("ResourceNotFoundException", refused.getErrorCode());
            assertEquals("Cannot find resource", refused.getMessage());
            assertEquals("ERROR_2902", refused.code());
        }
        assertEquals(Map.of(), service.storedTags(arn));
    }

    @Test
    void frameworkArnOfAnotherRegionNamesNothing() {
        String arn = service.createFramework("fw", null, List.of(control("BACKUP_RECOVERY_POINT_ENCRYPTED")),
                Map.of("env", "test"), null, "us-east-1").getFrameworkArn();

        assertThrows(BackupAuditException.class, () -> service.listTags(arn));
    }

    @Test
    void reportPlanArnOfAnotherRegionNamesNothing() {
        String arn = service.createReportPlan("plan", null, channel(null, null), setting("BACKUP_JOB_REPORT", null),
                Map.of("env", "test"), null, "us-east-1").getReportPlanArn();

        assertThrows(BackupAuditException.class, () -> service.listTags(arn));
    }

    @Test
    void iamReadsFrameworkAndReportPlanTagsFromThisService() {
        String frameworkArn = service.createFramework("fw", null, List.of(control("BACKUP_RECOVERY_POINT_ENCRYPTED")),
                Map.of("env", "test"), null, REGION).getFrameworkArn();
        String planArn = service.createReportPlan("plan", null, channel(null, null),
                setting("BACKUP_JOB_REPORT", null), Map.of("team", "a"), null, REGION).getReportPlanArn();
        BackupService backup = mock(BackupService.class);
        BackupStoredResourceArns arns = new BackupStoredResourceArns(backup, service,
                mock(BackupRestoreTestingService.class));

        assertEquals(Map.of("env", "test"), arns.storedTags(frameworkArn));
        assertEquals(Map.of("team", "a"), arns.storedTags(planArn));
        verifyNoInteractions(backup);
    }

    @Test
    void vaultAndPlanArnsAreNotAuditArns() {
        assertFalse(BackupAuditService.isAuditArn("arn:aws:backup:eu-west-2:741677900021:backup-vault:v"));
        assertFalse(BackupAuditService.isAuditArn("arn:aws:backup:eu-west-2:741677900021:backup-plan:p"));
        assertFalse(BackupAuditService.isAuditArn("not-an-arn"));
    }

    // ── Review follow-ups: IAM lookups, scope comparison, scope types, Regions, tag reads ────────────────

    /** IAM finds the ARN a framework or report plan of a name is stored under, the id Backup minted included. */
    @Test
    void iamFindsTheStoredArnOfAFrameworkOrReportPlanByItsName() {
        String frameworkArn = service.createFramework("fw", null, List.of(control("BACKUP_RECOVERY_POINT_ENCRYPTED")),
                Map.of(), null, REGION).getFrameworkArn();
        String planArn = service.createReportPlan("plan", null, channel(null, null),
                setting("BACKUP_JOB_REPORT", null), Map.of(), null, REGION).getReportPlanArn();
        BackupStoredResourceArns arns = new BackupStoredResourceArns(mock(BackupService.class), service,
                mock(BackupRestoreTestingService.class));

        assertEquals(Optional.of(frameworkArn), arns.find("framework", List.of("fw"), REGION));
        assertEquals(Optional.of(planArn), arns.find("reportPlan", List.of("plan"), REGION));
        assertEquals(Optional.empty(), arns.find("framework", List.of("plan"), REGION));
        assertEquals(Optional.empty(), arns.find("reportPlan", List.of("fw"), REGION));
        assertEquals(Optional.empty(), arns.find("framework", List.of("fw"), "us-east-1"));
        assertEquals(Optional.empty(), arns.find("backupVault", List.of("fw"), REGION));
        assertEquals(Optional.empty(), arns.find("framework", List.of(), REGION));
    }

    /** AWS refused a second framework whose scope named the same resource types in another order. */
    @Test
    void secondFrameworkWithTheSameResourceTypesInAnotherOrderIsRefused() {
        service.createFramework("fw", null, List.of(scoped(new ControlScope(null, List.of("S3", "EBS"), null))),
                Map.of(), null, REGION);

        assertRefused("AlreadyExistsException", exists("twin"), () -> service.createFramework("twin", null,
                List.of(scoped(new ControlScope(null, List.of("EBS", "S3"), null))), Map.of(), null, REGION));
        assertEquals(List.of("S3", "EBS"), firstScope("fw").complianceResourceTypes());
    }

    /** The order of a control's parameters, or of a scope's resource ids, does not make another control (inferred). */
    @Test
    void secondFrameworkWithTheSameParametersOrResourceIdsInAnotherOrderIsRefused() {
        String control = "BACKUP_PLAN_MIN_FREQUENCY_AND_MIN_RETENTION_CHECK";
        service.createFramework("fw", null, List.of(new FrameworkControl(List.of(param("requiredRetentionDays", "35"),
                param("requiredFrequencyUnit", "hours")), control, null)), Map.of(), null, REGION);
        assertRefused("AlreadyExistsException", exists("twin"), () -> service.createFramework("twin", null,
                List.of(new FrameworkControl(List.of(param("requiredFrequencyUnit", "hours"),
                        param("requiredRetentionDays", "35")), control, null)), Map.of(), null, REGION));

        service.createFramework("ids", null, List.of(scoped(new ControlScope(List.of("a", "b"), List.of("S3"), null))),
                Map.of(), null, REGION);
        assertRefused("AlreadyExistsException", exists("ids_twin"), () -> service.createFramework("ids_twin", null,
                List.of(scoped(new ControlScope(List.of("b", "a"), List.of("S3"), null))), Map.of(), null, REGION));
    }

    /** Scope tags compare key by key: {@code {"a=b":"c"}} and {@code {"a":"b=c"}} are two frameworks on AWS. */
    @Test
    void scopeTagsThatPrintAlikeAreDifferentControls() {
        service.createFramework("fw", null, List.of(scoped(new ControlScope(null, null, Map.of("a=b", "c")))),
                Map.of(), null, REGION);

        assertNotNull(service.createFramework("other", null,
                List.of(scoped(new ControlScope(null, null, Map.of("a", "b=c")))), Map.of(), null, REGION));
    }

    /** A token replay must repeat the controls exactly: AWS refused one whose resource types were reordered. */
    @Test
    void repeatedTokenWithReorderedResourceTypesIsRefused() {
        service.createFramework("fw", null, List.of(scoped(new ControlScope(null, List.of("RDS", "EFS"), null))),
                Map.of(), "tok-1", REGION);

        assertRefused("AlreadyExistsException", exists("fw"), () -> service.createFramework("fw", null,
                List.of(scoped(new ControlScope(null, List.of("EFS", "RDS"), null))), Map.of(), "tok-1", REGION));
    }

    @ParameterizedTest
    @ValueSource(strings = {"NOPE", "s3", "DocumentDB", "StorageGateway"})
    void unknownResourceTypeIsRefused(String type) {
        assertRefused("InvalidParameterValueException", "Invalid compliance resource type " + type
                        + " in control BACKUP_RESOURCES_PROTECTED_BY_BACKUP_PLAN.",
                () -> service.createFramework("fw", null,
                        List.of(scoped(new ControlScope(null, List.of("S3", type), null))), Map.of(), null, REGION));
    }

    @Test
    void everyKnownResourceTypeIsAccepted() {
        service.createFramework("fw", null, List.of(scoped(new ControlScope(null, ALL_TYPES, null))), Map.of(), null,
                REGION);

        assertEquals(ALL_TYPES, firstScope("fw").complianceResourceTypes());
    }

    /** AWS prints the scope it refuses for the air-gapped vault control, whose scope must name resource types. */
    @Test
    void airGappedVaultControlRefusesAScopeWithoutResourceTypes() {
        assertRefused("InvalidParameterValueException", "Invalid control scope ControlScope(complianceResourceIds=null,"
                        + " complianceResourceTypes=null, tags=null). The control scope must include one or more resource"
                        + " types with or without a single tag key/value pair, or a combination of one resource type and"
                        + " one resource ID. Choose a valid control scope.",
                () -> airGapped(new ControlScope(null, null, null)));
        assertRefused("InvalidParameterValueException", "Invalid control scope ControlScope(complianceResourceIds=null,"
                        + " complianceResourceTypes=null, tags={k=v}). The control scope must include one or more"
                        + " resource types with or without a single tag key/value pair, or a combination of one resource"
                        + " type and one resource ID. Choose a valid control scope.",
                () -> airGapped(new ControlScope(null, null, Map.of("k", "v"))));
        assertRefused("InvalidParameterValueException", "Invalid control scope ControlScope(complianceResourceIds=null,"
                        + " complianceResourceTypes=[], tags=null). The control scope must include one or more resource"
                        + " types with or without a single tag key/value pair, or a combination of one resource type and"
                        + " one resource ID. Choose a valid control scope.",
                () -> airGapped(new ControlScope(null, List.of(), null)));
    }

    /** AWS documents and accepts {@code ["*"]} as every Region, and refuses it beside a Region. */
    @Test
    void reportSettingTakesTheAllRegionsWildcardAlone() {
        ReportPlan plan = service.createReportPlan("plan", null, channel(null, null),
                new ReportSetting("BACKUP_JOB_REPORT", null, null, null, List.of("*")), Map.of(), null, REGION);
        assertEquals(List.of("*"), plan.getReportSetting().regions());

        assertRefused("InvalidParameterValueException", "Invalid parameter Regions in this request.",
                () -> service.createReportPlan("other", null, channel(null, null),
                        new ReportSetting("BACKUP_JOB_REPORT", null, null, null, List.of("*", "us-east-1")),
                        Map.of(), null, REGION));
    }

    /**
     * Tag reads copy the stored map under the lock tag writes hold, so neither ListTags nor an IAM tag lookup sees
     * the map while a write changes it. Without the lock the copies fail with ConcurrentModificationException.
     */
    @Test
    void tagReadsDoNotRaceTagWrites() throws Exception {
        String arn = service.createFramework("fw", null, List.of(control("BACKUP_RECOVERY_POINT_ENCRYPTED")),
                Map.of(), null, REGION).getFrameworkArn();
        BackupStoredResourceArns arns = new BackupStoredResourceArns(mock(BackupService.class), service,
                mock(BackupRestoreTestingService.class));
        List<Throwable> failures = new CopyOnWriteArrayList<>();
        AtomicBoolean done = new AtomicBoolean();
        Thread writer = new Thread(() -> {
            for (int i = 0; i < 20_000 && failures.isEmpty(); i++) {
                service.tagResource(arn, Map.of("k" + (i % 64), "v"));
                service.untagResource(arn, List.of("k" + ((i + 32) % 64)));
            }
            done.set(true);
        });
        writer.start();
        try {
            while (!done.get() && failures.isEmpty()) {
                try {
                    service.listTags(arn);
                    arns.storedTags(arn);
                } catch (RuntimeException e) {
                    failures.add(e);
                }
            }
        } finally {
            writer.join();
        }
        assertEquals(List.of(), failures);
    }

    // ── Helpers ────────────────────────────────────────────────────────────────

    private void createWith(String controlName, ControlInputParameter... parameters) {
        service.createFramework("fw_" + controlName.toLowerCase(), null,
                List.of(new FrameworkControl(List.of(parameters), controlName, null)), Map.of(), null, REGION);
    }

    private ControlScope firstScope(String framework) {
        return service.describeFramework(framework, REGION).getFrameworkControls().getFirst().controlScope();
    }

    private static FrameworkControl scoped(ControlScope scope) {
        return new FrameworkControl(List.of(), "BACKUP_RESOURCES_PROTECTED_BY_BACKUP_PLAN", scope);
    }

    private void airGapped(ControlScope scope) {
        service.createFramework("air", null, List.of(new FrameworkControl(List.of(param("recoveryPointAgeValue", "1"),
                param("recoveryPointAgeUnit", "days")), "RESOURCES_IN_LOGICALLY_AIR_GAPPED_VAULT", scope)), Map.of(),
                null, REGION);
    }

    private static FrameworkControl control(String name) {
        return new FrameworkControl(List.of(), name, null);
    }

    private static ControlInputParameter param(String name, String value) {
        return new ControlInputParameter(name, value);
    }

    private static ReportDeliveryChannel channel(List<String> formats, String prefix) {
        return new ReportDeliveryChannel(formats, BUCKET, prefix);
    }

    private static ReportSetting setting(String template, List<String> frameworkArns) {
        return new ReportSetting(template, frameworkArns, null, null, null);
    }

    private static String exists(String name) {
        return "A framework with these controls and configurations already exists in this account " + ACCOUNT
                + ". To create new framework " + name + ", change the number or scope of the controls.";
    }

    private static void assertRefused(String code, String message, Executable call) {
        AwsException refused = assertThrows(AwsException.class, call);
        assertEquals(code, refused.getErrorCode());
        assertEquals(message, refused.getMessage());
    }
}
