package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudwatch.CloudWatchClient;
import software.amazon.awssdk.services.cloudwatch.model.CloudWatchException;
import software.amazon.awssdk.services.cloudwatch.model.ComparisonOperator;
import software.amazon.awssdk.services.cloudwatch.model.Statistic;

import java.net.URI;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A condition on {@code aws:ResourceTag} reads the tags CloudWatch keeps on an alarm, a dashboard and a Contributor
 * Insights rule, types the request-resources table gives resource-tag keys: a caller allowed
 * {@code cloudwatch:DeleteAlarms}, {@code cloudwatch:GetDashboard} and {@code cloudwatch:DisableInsightRules} only on
 * resources tagged {@code team=blue} acts on the blue one and is refused the red one.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudWatchResourceTagIamIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final Region REGION = Region.US_EAST_1;

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void anAlarmIsCheckedWithItsTags() {
        alarmsAreCheckedWithTheirTags("blue-" + suffix(), "red-" + suffix());
    }

    /**
     * An alarm is read as an alarm by the resource part its ARN starts with, whatever its name holds: one named like a
     * dashboard or a metric stream is checked with its own tags, not none.
     */
    @Test
    void anAlarmNamedLikeAnotherKindIsCheckedWithItsOwnTags() {
        alarmsAreCheckedWithTheirTags("blue:dashboard/" + suffix(), "red:metric-stream/" + suffix());
    }

    private void alarmsAreCheckedWithTheirTags(String blue, String red) {
        try (CloudWatchClient admin = admin()) {
            for (String[] alarm : new String[][] {{blue, "blue"}, {red, "red"}}) {
                admin.putMetricAlarm(r -> r.alarmName(alarm[0]).namespace("Floci/Test").metricName("Errors")
                        .statistic(Statistic.SUM).period(60).evaluationPeriods(1).threshold(1.0)
                        .comparisonOperator(ComparisonOperator.GREATER_THAN_THRESHOLD)
                        .tags(t -> t.key("team").value(alarm[1])));
            }
            cleanup.register(() -> {
                try (CloudWatchClient owner = admin()) {
                    owner.deleteAlarms(r -> r.alarmNames(red));
                }
            });
        }
        try (CloudWatchClient caller = blueOnly("cloudwatch:DeleteAlarms")) {
            denied(() -> caller.deleteAlarms(r -> r.alarmNames(red)));
            caller.deleteAlarms(r -> r.alarmNames(blue));
        }
    }

    @Test
    void aDashboardIsCheckedWithItsTags() {
        String blue = "blue-" + suffix();
        String red = "red-" + suffix();
        try (CloudWatchClient admin = admin()) {
            for (String[] dashboard : new String[][] {{blue, "blue"}, {red, "red"}}) {
                admin.putDashboard(r -> r.dashboardName(dashboard[0]).dashboardBody("{\"widgets\":[]}"));
                String arn = "arn:aws:cloudwatch::" + ACCOUNT + ":dashboard/" + dashboard[0];
                admin.tagResource(r -> r.resourceARN(arn).tags(t -> t.key("team").value(dashboard[1])));
                cleanup.register(() -> {
                    try (CloudWatchClient owner = admin()) {
                        owner.deleteDashboards(r -> r.dashboardNames(dashboard[0]));
                    }
                });
            }
        }
        try (CloudWatchClient caller = blueOnly("cloudwatch:GetDashboard")) {
            denied(() -> caller.getDashboard(r -> r.dashboardName(red)));
            assertEquals(blue, caller.getDashboard(r -> r.dashboardName(blue)).dashboardName());
        }
    }

    @Test
    void anInsightRuleIsCheckedWithItsTags() {
        String blue = "blue-" + suffix();
        String red = "red-" + suffix();
        try (CloudWatchClient admin = admin()) {
            for (String[] rule : new String[][] {{blue, "blue"}, {red, "red"}}) {
                cleanup.register(() -> {
                    try (CloudWatchClient owner = admin()) {
                        owner.deleteInsightRules(r -> r.ruleNames(rule[0]));
                    }
                });
                admin.putInsightRule(r -> r.ruleName(rule[0]).tags(t -> t.key("team").value(rule[1]))
                        .ruleDefinition("""
                                {"Schema":{"Name":"CloudWatchLogRule","Version":1},"LogFormat":"JSON",
                                 "LogGroupNames":["/app"],"Contribution":{"Keys":["$.ip"],"Filters":[]},
                                 "AggregateOn":"Count"}"""));
            }
        }
        try (CloudWatchClient caller = blueOnly("cloudwatch:DisableInsightRules")) {
            denied(() -> caller.disableInsightRules(r -> r.ruleNames(red)));
            assertTrue(caller.disableInsightRules(r -> r.ruleNames(blue)).failures().isEmpty());
        }
    }

    private CloudWatchClient admin() {
        return AwsTestClients.create(CloudWatchClient.builder(), ACCOUNT, REGION, endpoint);
    }

    private CloudWatchClient blueOnly(String action) {
        String name = "tags-" + suffix();
        String authorization = auth(ACCOUNT, REGION.id(), "iam");
        UserCredentials user = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), authorization, name);
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), authorization, name, "blue", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"%s","Resource":"*",
                "Condition":{"StringEquals":{"aws:ResourceTag/team":"blue"}}}]}""".formatted(action));
        return AwsTestClients.create(CloudWatchClient.builder(), user.accessKeyId(), user.secretAccessKey(), REGION,
                endpoint);
    }

    private static void denied(Runnable call) {
        CloudWatchException e = assertThrows(CloudWatchException.class, call::run);
        assertTrue(e.awsErrorDetails().errorCode().startsWith("AccessDenied"), e.awsErrorDetails().errorCode());
    }

    private static String suffix() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
