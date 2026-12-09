package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testutil.AwsRequestSigner;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudwatch.CloudWatchClient;
import software.amazon.awssdk.services.cloudwatch.model.ComparisonOperator;
import software.amazon.awssdk.services.cloudwatch.model.MetricAlarm;
import software.amazon.awssdk.services.cloudwatch.model.Statistic;
import software.amazon.awssdk.services.cloudwatch.model.Tag;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * CloudWatch's Query handler reads every member a list numbers, past a gap, so IAM checks each of them: a caller
 * allowed only the alarms and dashboards named {@code allowed-*} is refused a delete that names one of those and
 * another after a gap, and nothing is deleted; and a tag past a gap is a request tag, which a policy can require or
 * deny.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudWatchQueryListGapIamIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final Region REGION = Region.US_EAST_1;

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void anAlarmOrDashboardPastAGapIsCheckedLikeTheRest() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String allowed = "allowed-" + suffix;
        String allowedToo = "allowed-too-" + suffix;
        String other = "other-" + suffix;
        try (CloudWatchClient admin = admin()) {
            for (String name : List.of(allowed, allowedToo, other)) {
                admin.putMetricAlarm(r -> r.alarmName(name).namespace("Floci/Test").metricName("Errors")
                        .statistic(Statistic.SUM).period(60).evaluationPeriods(1).threshold(1.0)
                        .comparisonOperator(ComparisonOperator.GREATER_THAN_THRESHOLD));
                admin.putDashboard(r -> r.dashboardName(name).dashboardBody("{\"widgets\":[]}"));
            }
        }
        cleanup.register(() -> {
            try (CloudWatchClient owner = admin()) {
                owner.deleteAlarms(r -> r.alarmNames(allowed, allowedToo, other));
                owner.deleteDashboards(r -> r.dashboardNames(allowed, allowedToo, other));
            }
        });
        AwsRequestSigner caller = allowedOnly(suffix, """
                {"Effect":"Allow","Action":["cloudwatch:DeleteAlarms","cloudwatch:DeleteDashboards"],"Resource":[
                "arn:aws:cloudwatch:us-east-1:000000000000:alarm:allowed-*",
                "arn:aws:cloudwatch::000000000000:dashboard/allowed-*"]}""");

        denied(query(caller, "Action", "DeleteAlarms", "AlarmNames.member.1", allowed,
                "AlarmNames.member.3", other));
        denied(query(caller, "Action", "DeleteDashboards", "DashboardNames.member.1", allowed,
                "DashboardNames.member.3", other));
        try (CloudWatchClient admin = admin()) {
            assertEquals(3, admin.describeAlarms(r -> r.alarmNames(allowed, allowedToo, other)).metricAlarms().size());
            assertEquals(3, admin.listDashboards(r -> { }).dashboardEntries().stream()
                    .filter(entry -> entry.dashboardName().endsWith(suffix)).count());
        }

        query(caller, "Action", "DeleteAlarms", "AlarmNames.member.1", allowed,
                "AlarmNames.member.3", allowedToo).then().statusCode(200);
        try (CloudWatchClient admin = admin()) {
            assertEquals(List.of(other), admin.describeAlarms(r -> r.alarmNames(allowed, allowedToo, other))
                    .metricAlarms().stream().map(MetricAlarm::alarmName).toList());
        }
    }

    /**
     * A tag past a gap is one the alarm gets, so a policy requiring it allows the alarm and one denying it refuses it.
     */
    @Test
    void aTagPastAGapIsARequestTag() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String required = "required-" + suffix;
        String denied = "denied-" + suffix;
        cleanup.register(() -> {
            try (CloudWatchClient owner = admin()) {
                owner.deleteAlarms(r -> r.alarmNames(required, denied));
            }
        });

        AwsRequestSigner requiring = allowedOnly("req-" + suffix, """
                {"Effect":"Allow","Action":"cloudwatch:PutMetricAlarm","Resource":"*",
                "Condition":{"StringEquals":{"aws:RequestTag/owner":"x"}}},
                {"Effect":"Allow","Action":"cloudwatch:TagResource","Resource":"*"}""");
        gappedTags(requiring, required).then().statusCode(200);
        try (CloudWatchClient admin = admin()) {
            String arn = admin.describeAlarms(r -> r.alarmNames(required)).metricAlarms().getFirst().alarmArn();
            assertEquals(Map.of("team", "blue", "owner", "x"), admin.listTagsForResource(r -> r.resourceARN(arn))
                    .tags().stream().collect(Collectors.toMap(Tag::key, Tag::value)));
        }

        AwsRequestSigner denying = allowedOnly("deny-" + suffix, """
                {"Effect":"Allow","Action":["cloudwatch:PutMetricAlarm","cloudwatch:TagResource"],"Resource":"*"},
                {"Effect":"Deny","Action":"cloudwatch:PutMetricAlarm","Resource":"*",
                "Condition":{"ForAnyValue:StringEquals":{"aws:TagKeys":"owner"}}}""");
        denied(gappedTags(denying, denied));
        try (CloudWatchClient admin = admin()) {
            assertTrue(admin.describeAlarms(r -> r.alarmNames(denied)).metricAlarms().isEmpty());
        }
    }

    /** A Query {@code PutMetricAlarm} tagging the alarm {@code team=blue} at 1 and {@code owner=x} at 3. */
    private Response gappedTags(AwsRequestSigner caller, String alarm) {
        return query(caller, "Action", "PutMetricAlarm", "AlarmName", alarm, "Namespace", "Floci/Test",
                "MetricName", "Errors", "Statistic", "Sum", "Period", "60", "EvaluationPeriods", "1",
                "Threshold", "1", "ComparisonOperator", "GreaterThanThreshold",
                "Tags.member.1.Key", "team", "Tags.member.1.Value", "blue",
                "Tags.member.3.Key", "owner", "Tags.member.3.Value", "x");
    }

    private CloudWatchClient admin() {
        return AwsTestClients.create(CloudWatchClient.builder(), ACCOUNT, REGION, endpoint);
    }

    private AwsRequestSigner allowedOnly(String suffix, String statements) {
        String name = "gap-" + suffix;
        String authorization = auth(ACCOUNT, REGION.id(), "iam");
        UserCredentials user = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), authorization, name);
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), authorization, name, "gap",
                "{\"Version\":\"2012-10-17\",\"Statement\":[" + statements + "]}");
        return AwsRequestSigner.signedAs(user.accessKeyId(), user.secretAccessKey(), "monitoring")
                .inRegion(REGION.id());
    }

    /** A signed Query POST of the parameters given as name, value, name, value. */
    private Response query(AwsRequestSigner caller, String... parameters) {
        Map<String, String> form = new LinkedHashMap<>();
        for (int i = 0; i < parameters.length; i += 2) {
            form.put(parameters[i], parameters[i + 1]);
        }
        return given().port(endpoint.getPort()).filter(caller).contentType("application/x-www-form-urlencoded")
                .formParams(form).formParam("Version", "2010-08-01").post("/");
    }

    private static void denied(Response response) {
        response.then().statusCode(403).body(containsString("AccessDenied"));
    }
}
