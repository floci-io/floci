package io.floci.aws.services.backup;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedIamUsers;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.backup.BackupClient;
import software.amazon.awssdk.services.backup.model.BackupException;
import software.amazon.awssdk.services.backup.model.ControlScope;
import software.amazon.awssdk.services.backup.model.FrameworkControl;
import software.amazon.awssdk.services.backup.model.ReportDeliveryChannel;
import software.amazon.awssdk.services.backup.model.ReportSetting;

import java.net.URI;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * IAM checks the framework or report plan a name-based request names against the ARN Backup stored it under, the id
 * it minted included: Describe, Update and Delete name one by its name alone, so without that lookup a statement
 * naming the exact ARN would match nothing, and an {@code aws:ResourceTag} condition would read no tags.
 */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class BackupAuditIamIntegrationTest {

    @TestHTTPResource("/")
    URI endpoint;

    @Test
    void anExactFrameworkArnAllowReachesThatFrameworkAndNoOther() throws Exception {
        try (BackupClient admin = client("test", "test")) {
            String name = name("fw");
            String other = name("fw_other");
            String arn = framework(admin, name, "BACKUP_RECOVERY_POINT_ENCRYPTED");
            framework(admin, other, "BACKUP_RESOURCES_PROTECTED_BY_BACKUP_PLAN");
            try (SignedIamUsers.User user = user("Allow", "backup:DescribeFramework", arn);
                 BackupClient caller = client(user.accessKeyId(), user.secretAccessKey())) {
                assertEquals(arn, caller.describeFramework(r -> r.frameworkName(name)).frameworkArn());
                denied(() -> caller.describeFramework(r -> r.frameworkName(other)));
            } finally {
                admin.deleteFramework(r -> r.frameworkName(name));
                admin.deleteFramework(r -> r.frameworkName(other));
            }
        }
    }

    @Test
    void anExactArnDenyStopsDeletionDespiteABroaderAllow() throws Exception {
        try (BackupClient admin = client("test", "test")) {
            String fw = name("fw_kept");
            String plan = name("rp_kept");
            String frameworkArn = framework(admin, fw, "BACKUP_RECOVERY_POINT_ENCRYPTED");
            String planArn = reportPlan(admin, plan, Map.of());
            try (SignedIamUsers.User user = user("Deny", "backup:Delete*", frameworkArn + "\",\"" + planArn);
                 BackupClient caller = client(user.accessKeyId(), user.secretAccessKey())) {
                denied(() -> caller.deleteFramework(r -> r.frameworkName(fw)));
                denied(() -> caller.deleteReportPlan(r -> r.reportPlanName(plan)));
                assertEquals(frameworkArn, admin.describeFramework(r -> r.frameworkName(fw)).frameworkArn());
                assertEquals(planArn, admin.describeReportPlan(r -> r.reportPlanName(plan)).reportPlan().reportPlanArn());
            } finally {
                admin.deleteFramework(r -> r.frameworkName(fw));
                admin.deleteReportPlan(r -> r.reportPlanName(plan));
            }
        }
    }

    /**
     * An {@code aws:ResourceTag} condition reads the tags Backup holds on the report plan a request names by its
     * name, so an allow on one team's tag lets the caller describe and update that team's plan and not another's.
     */
    @Test
    void aResourceTagConditionReadsTheTagsOfTheReportPlanANameNames() throws Exception {
        try (BackupClient admin = client("test", "test")) {
            String tagged = name("rp_data");
            String other = name("rp_web");
            reportPlan(admin, tagged, Map.of("team", "data"));
            reportPlan(admin, other, Map.of("team", "web"));
            try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "backup-audit-", "access",
                    "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
                            + "\"Action\":[\"backup:DescribeReportPlan\",\"backup:UpdateReportPlan\"],\"Resource\":\"*\","
                            + "\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/team\":\"data\"}}}]}");
                 BackupClient caller = client(user.accessKeyId(), user.secretAccessKey())) {
                assertEquals(tagged, caller.describeReportPlan(r -> r.reportPlanName(tagged)).reportPlan().reportPlanName());
                caller.updateReportPlan(r -> r.reportPlanName(tagged).reportPlanDescription("updated"));
                denied(() -> caller.describeReportPlan(r -> r.reportPlanName(other)));
                denied(() -> caller.updateReportPlan(r -> r.reportPlanName(other).reportPlanDescription("updated")));
                assertEquals("updated",
                        admin.describeReportPlan(r -> r.reportPlanName(tagged)).reportPlan().reportPlanDescription());
            } finally {
                admin.deleteReportPlan(r -> r.reportPlanName(tagged));
                admin.deleteReportPlan(r -> r.reportPlanName(other));
            }
        }
    }

    /** Get, Update and Delete name a restore testing plan by its name alone, so IAM looks up the ARN it is stored under. */
    @Test
    void aRestoreTestingPlanIsJudgedByItsStoredArnAndTags() throws Exception {
        try (BackupClient admin = client("test", "test")) {
            String allowed = name("rt_data");
            String other = name("rt_web");
            try {
                restoreTestingPlan(admin, other, "web");
                String arn = restoreTestingPlan(admin, allowed, "data");
                try (SignedIamUsers.User user = user("Allow", "backup:*RestoreTestingPlan", arn)) {
                    reachesOnly(user, allowed, arn, other);
                }
                String recreated = restoreTestingPlan(admin, allowed, "data");
                try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "backup-audit-", "access",
                        "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
                                + "\"Action\":\"backup:*RestoreTestingPlan\",\"Resource\":\"*\","
                                + "\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/team\":\"data\"}}}]}")) {
                    reachesOnly(user, allowed, recreated, other);
                }
            } finally {
                // Deleting a plan that was never created, or is already gone, is no error.
                admin.deleteRestoreTestingPlan(r -> r.restoreTestingPlanName(allowed));
                admin.deleteRestoreTestingPlan(r -> r.restoreTestingPlanName(other));
            }
        }
    }

    /** Gets, updates and deletes {@code allowed} as {@code user}, and is denied all three on {@code other}. */
    private void reachesOnly(SignedIamUsers.User user, String allowed, String arn, String other) {
        try (BackupClient caller = client(user.accessKeyId(), user.secretAccessKey())) {
            denied(() -> caller.getRestoreTestingPlan(r -> r.restoreTestingPlanName(other)));
            denied(() -> caller.updateRestoreTestingPlan(r -> r.restoreTestingPlanName(other)
                    .restoreTestingPlan(p -> p.startWindowHours(2))));
            denied(() -> caller.deleteRestoreTestingPlan(r -> r.restoreTestingPlanName(other)));
            assertEquals(arn, caller.getRestoreTestingPlan(r -> r.restoreTestingPlanName(allowed))
                    .restoreTestingPlan().restoreTestingPlanArn());
            assertEquals(arn, caller.updateRestoreTestingPlan(r -> r.restoreTestingPlanName(allowed)
                    .restoreTestingPlan(p -> p.startWindowHours(2))).restoreTestingPlanArn());
            caller.deleteRestoreTestingPlan(r -> r.restoreTestingPlanName(allowed));
        }
    }

    private static String restoreTestingPlan(BackupClient admin, String name, String team) {
        return admin.createRestoreTestingPlan(r -> r.tags(Map.of("team", team)).restoreTestingPlan(
                p -> p.restoreTestingPlanName(name).scheduleExpression("cron(0 5 ? * * *)")
                        .recoveryPointSelection(s -> s.algorithm("LATEST_WITHIN_WINDOW").includeVaults("*")
                                .recoveryPointTypesWithStrings("SNAPSHOT")))).restoreTestingPlanArn();
    }

    private static String name(String label) {
        return label + "_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    /** A framework of one control, scoped to a tag of its own name so no other test's framework is its twin. */
    private static String framework(BackupClient admin, String name, String control) {
        return admin.createFramework(r -> r.frameworkName(name)
                .frameworkControls(FrameworkControl.builder().controlName(control)
                        .controlScope(ControlScope.builder().tags(Map.of("test", name)).build()).build()))
                .frameworkArn();
    }

    private static String reportPlan(BackupClient admin, String name, Map<String, String> tags) {
        return admin.createReportPlan(r -> r.reportPlanName(name)
                .reportDeliveryChannel(ReportDeliveryChannel.builder().s3BucketName("audit-reports").build())
                .reportSetting(ReportSetting.builder().reportTemplate("BACKUP_JOB_REPORT").build())
                .reportPlanTags(tags)).reportPlanArn();
    }

    /** A user allowed or denied {@code action} on {@code resource}; a deny comes with an allow of everything. */
    private SignedIamUsers.User user(String effect, String action, String resource) throws Exception {
        String allow = "Deny".equals(effect) ? "{\"Effect\":\"Allow\",\"Action\":\"backup:*\",\"Resource\":\"*\"}," : "";
        return SignedIamUsers.createUser(endpoint, "backup-audit-", "access",
                "{\"Version\":\"2012-10-17\",\"Statement\":[" + allow + "{\"Effect\":\"" + effect
                        + "\",\"Action\":\"" + action + "\",\"Resource\":[\"" + resource + "\"]}]}");
    }

    private BackupClient client(String key, String secret) {
        return AwsTestClients.create(BackupClient.builder(), key, secret, Region.US_EAST_1, endpoint);
    }

    private static void denied(Runnable request) {
        assertEquals(403, assertThrows(BackupException.class, request::run).statusCode());
    }
}
