package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testutil.AwsRequestSigner;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;

/**
 * CloudWatch's PromQL discovery operations are authorized as the user guide's "IAM permissions for PromQL" table gives
 * them, GetSeries and GetLabels on either of its paths as {@code cloudwatch:ListMetrics}, and serve only a request
 * signed with Signature Version 4.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class PromQlIamIntegrationTest {

    private static final String ACCOUNT = "111111111111";

    @TestHTTPResource("/")
    URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void discoveryIsAuthorizedAsListMetrics() {
        UserCredentials lister = user("promql-list-" + suffix(), "cloudwatch:ListMetrics");
        UserCredentials querier = user("promql-query-" + suffix(), "cloudwatch:GetMetricData");

        series(lister).then().statusCode(200).body("status", equalTo("success"));
        labels(lister).then().statusCode(200).body("status", equalTo("success"));
        labelValues(lister).then().statusCode(200).body("status", equalTo("success"));

        series(querier).then().statusCode(403).body(containsString("cloudwatch:ListMetrics"));
        labels(querier).then().statusCode(403).body(containsString("cloudwatch:ListMetrics"));
        labelValues(querier).then().statusCode(403).body(containsString("cloudwatch:ListMetrics"));
    }

    /**
     * QueryMetrics needs both actions the PromQL permissions give a query: "To execute PromQL queries, you need both
     * cloudwatch:GetMetricData and cloudwatch:ListMetrics permissions".
     */
    @Test
    void aQueryNeedsGetMetricDataAndListMetrics() {
        UserCredentials lister = user("promql-qlist-" + suffix(), "cloudwatch:ListMetrics");
        UserCredentials querier = user("promql-qget-" + suffix(), "cloudwatch:GetMetricData");
        UserCredentials both = user("promql-qboth-" + suffix(), "cloudwatch:GetMetricData", "cloudwatch:ListMetrics");

        query(both).then().statusCode(200).body("status", equalTo("success"));
        query(lister).then().statusCode(403).body(containsString("cloudwatch:GetMetricData"));
        query(querier).then().statusCode(403).body(containsString("cloudwatch:ListMetrics"));
        // A range query is QueryMetrics too.
        range(both).then().statusCode(200).body("data.resultType", equalTo("matrix"));
        range(lister).then().statusCode(403).body(containsString("cloudwatch:GetMetricData"));
        range(querier).then().statusCode(403).body(containsString("cloudwatch:ListMetrics"));
    }

    @Test
    void anUnsignedRequestIsRefused() {
        given().queryParam("match[]", "{\"m\"}").queryParam("start", 0).queryParam("end", 60)
                .get("/api/v1/series")
                .then().statusCode(403).body(containsString("MissingAuthenticationTokenException"));
    }

    private static Response series(UserCredentials caller) {
        return signed(caller).queryParam("match[]", "{\"m\"}").queryParam("start", 0).queryParam("end", 60)
                .get("/api/v1/series");
    }

    private static Response labels(UserCredentials caller) {
        return signed(caller).contentType("application/x-www-form-urlencoded").body("").post("/api/v1/labels");
    }

    private static Response query(UserCredentials caller) {
        return signed(caller).queryParam("query", "sum({\"m\"})").queryParam("time", 60).get("/api/v1/query");
    }

    private static Response range(UserCredentials caller) {
        return signed(caller).queryParam("query", "sum({\"m\"})").queryParam("start", 0).queryParam("end", 60)
                .queryParam("step", 15).get("/api/v1/query_range");
    }

    private static Response labelValues(UserCredentials caller) {
        return signed(caller).get("/api/v1/label/__name__/values");
    }

    private static RequestSpecification signed(UserCredentials caller) {
        return given().filter(AwsRequestSigner.signedAs(caller.accessKeyId(), caller.secretAccessKey(), "monitoring"));
    }

    private UserCredentials user(String name, String... actions) {
        UserCredentials keys = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ACCOUNT, "iam"), name);
        List<String> statements = new ArrayList<>();
        for (String action : actions) {
            statements.add(EnforcementFixtures.statement("Allow", action, "*"));
        }
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ACCOUNT, "iam"), name, "grant",
                "{\"Version\":\"2012-10-17\",\"Statement\":[" + String.join(",", statements) + "]}");
        return keys;
    }

    private static String suffix() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
