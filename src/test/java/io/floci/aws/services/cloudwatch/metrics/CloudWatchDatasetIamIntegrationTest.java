package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.services.ecs.container.EcsTaskRoleCredentials;
import io.floci.aws.services.iam.model.SessionCredential;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testutil.AwsRequestSigner;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;

/**
 * What the CloudWatch user guide says acts on an account's Dataset is authorized on its one dataset, the default one
 * in the request's account and Region: PutMetricData sent to the OTLP endpoint, which CloudTrail logs on
 * {@code arn:aws:cloudwatch:us-east-1:111122223333:dataset/default} in the guide's example, and the PromQL operations.
 * The classic PutMetricData, which CloudTrail logs on a Metric, is decided as its row gives it, on every resource.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudWatchDatasetIamIntegrationTest {

    private static final String ACCOUNT = "111111111111";
    private static final String DATASET = "arn:aws:cloudwatch:us-east-1:" + ACCOUNT + ":dataset/default";
    private static final String OTHER_ACCOUNTS = "arn:aws:cloudwatch:us-east-1:222222222222:dataset/default";
    private static final String OTHER_REGIONS = "arn:aws:cloudwatch:eu-west-1:" + ACCOUNT + ":dataset/default";
    /** An account of its own for the scraper's service-linked role, whose name is the same in every account. */
    private static final String SCRAPER_ACCOUNT = "555544443333";
    private static final String SCRAPER_ROLE = "AWSServiceRoleForAmazonPrometheusScraper";

    @TestHTTPResource("/")
    URI baseUri;

    @Inject
    EcsTaskRoleCredentials sessions;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void otlpMetricsAreAuthorizedOnTheDefaultDatasetOfTheRequestsAccountAndRegion() {
        otlp(signer(user("otlp-own-", DATASET, "cloudwatch:PutMetricData"))).statusCode(200);
        otlp(signer(user("otlp-any-", "arn:aws:cloudwatch:*:*:dataset/*", "cloudwatch:PutMetricData")))
                .statusCode(200);
        otlp(signer(user("otlp-account-", OTHER_ACCOUNTS, "cloudwatch:PutMetricData"))).statusCode(403);
        otlp(signer(user("otlp-region-", OTHER_REGIONS, "cloudwatch:PutMetricData"))).statusCode(403);
    }

    /** The dataset is read for the OTLP endpoint's path alone: the classic PutMetricData stays on every resource. */
    @Test
    void theClassicPutMetricDataIsDecidedOnEveryResource() {
        AwsRequestSigner dataset = signer(user("classic-ds-", "arn:aws:cloudwatch:*:*:dataset/*",
                "cloudwatch:PutMetricData"));
        AwsRequestSigner anything = signer(user("classic-any-", "*", "cloudwatch:PutMetricData"));

        classic(dataset).statusCode(403).body(containsString("cloudwatch:PutMetricData"));
        classic(anything).statusCode(200);
        otlp(anything).statusCode(200);
    }

    /**
     * A scraper writing to CloudWatch sends OTLP signed as its service-linked role, which
     * {@code AmazonPrometheusScraperServiceRolePolicy} allows {@code cloudwatch:PutMetricData} on
     * {@code arn:aws:cloudwatch:*:*:dataset/*} alone, where the principal's account is the resource's.
     */
    @Test
    void theScrapersRoleWritesOtlpMetricsToItsAccountsDataset() {
        String roleArn = given().contentType("application/x-www-form-urlencoded")
                .header("Authorization", auth(SCRAPER_ACCOUNT, "iam"))
                .formParam("Action", "CreateServiceLinkedRole").formParam("Version", "2010-05-08")
                .formParam("AWSServiceName", "scraper.aps.amazonaws.com").post("/")
                .then().statusCode(200).extract().xmlPath()
                .getString("CreateServiceLinkedRoleResponse.CreateServiceLinkedRoleResult.Role.Arn");
        cleanup.register(() -> given().contentType("application/x-www-form-urlencoded")
                .header("Authorization", auth(SCRAPER_ACCOUNT, "iam"))
                .formParam("Action", "DeleteServiceLinkedRole").formParam("Version", "2010-05-08")
                .formParam("RoleName", SCRAPER_ROLE).post("/"));
        String scraper = "arn:aws:aps:us-east-1:" + SCRAPER_ACCOUNT + ":scraper/s-" + suffix();
        Instant now = Instant.now();
        String path = sessions.issue(scraper, roleArn, SCRAPER_ACCOUNT, "collector", now).orElseThrow();
        cleanup.register(() -> sessions.revoke(scraper));
        SessionCredential session = sessions.resolveByPath(path, now).orElseThrow();
        AwsRequestSigner role = AwsRequestSigner.signedAs(session.getAccessKeyId(), session.getSecretAccessKey(),
                "monitoring").withSessionToken(session.getSessionToken());

        otlp(role).statusCode(200);
        classic(role).statusCode(403).body(containsString("cloudwatch:PutMetricData"));
    }

    /** A query needs both of its actions on the dataset; a discovery needs ListMetrics on it. */
    @Test
    void promQlIsAuthorizedOnTheDefaultDataset() {
        AwsRequestSigner own = signer(user("promql-own-", DATASET, "cloudwatch:GetMetricData",
                "cloudwatch:ListMetrics"));
        AwsRequestSigner other = signer(user("promql-other-", OTHER_ACCOUNTS, "cloudwatch:GetMetricData",
                "cloudwatch:ListMetrics"));
        AwsRequestSigner getOnly = signer(user("promql-get-", DATASET, "cloudwatch:GetMetricData"));

        query(own).statusCode(200).body("status", equalTo("success"));
        series(own).statusCode(200).body("status", equalTo("success"));
        labels(own).statusCode(200).body("status", equalTo("success"));
        query(other).statusCode(403).body(containsString("cloudwatch:GetMetricData"));
        series(other).statusCode(403).body(containsString("cloudwatch:ListMetrics"));
        labels(other).statusCode(403).body(containsString("cloudwatch:ListMetrics"));
        // The companion ListMetrics is decided on the query's dataset too.
        query(getOnly).statusCode(403).body(containsString("cloudwatch:ListMetrics"));
    }

    private static ValidatableResponse otlp(AwsRequestSigner signer) {
        return given().filter(signer).contentType("application/json").body("{}").post("/v1/metrics").then();
    }

    private static ValidatableResponse classic(AwsRequestSigner signer) {
        return given().filter(signer).contentType("application/x-www-form-urlencoded")
                .formParam("Action", "PutMetricData").formParam("Version", "2010-08-01")
                .formParam("Namespace", "Dataset/Test").formParam("MetricData.member.1.MetricName", "m")
                .formParam("MetricData.member.1.Value", "1").post("/").then();
    }

    private static ValidatableResponse query(AwsRequestSigner signer) {
        return given().filter(signer).queryParam("query", "sum({\"m\"})").queryParam("time", 60).get("/api/v1/query")
                .then();
    }

    private static ValidatableResponse series(AwsRequestSigner signer) {
        return given().filter(signer).queryParam("match[]", "{\"m\"}").queryParam("start", 0).queryParam("end", 60)
                .get("/api/v1/series").then();
    }

    private static ValidatableResponse labels(AwsRequestSigner signer) {
        return given().filter(signer).get("/api/v1/labels").then();
    }

    private static AwsRequestSigner signer(UserCredentials caller) {
        return AwsRequestSigner.signedAs(caller.accessKeyId(), caller.secretAccessKey(), "monitoring");
    }

    private UserCredentials user(String prefix, String resource, String... actions) {
        String name = prefix + suffix();
        UserCredentials keys = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ACCOUNT, "iam"), name);
        List<String> statements = new ArrayList<>();
        for (String action : actions) {
            statements.add(EnforcementFixtures.statement("Allow", action, resource));
        }
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ACCOUNT, "iam"), name, "grant",
                "{\"Version\":\"2012-10-17\",\"Statement\":[" + String.join(",", statements) + "]}");
        return keys;
    }

    private static String suffix() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
