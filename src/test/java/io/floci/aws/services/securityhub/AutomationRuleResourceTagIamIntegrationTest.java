package io.floci.aws.services.securityhub;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;

/** A condition on {@code aws:ResourceTag} reads the tags Security Hub keeps on an automation rule. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class AutomationRuleResourceTagIamIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "eu-west-3";

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void anAutomationRuleIsCheckedWithItsTags() {
        String admin = auth(ACCOUNT, REGION, "securityhub");
        post("/accounts", "{}", admin);
        String blue = rule(admin, "blue");
        String red = rule(admin, "red");
        String name = "rules-" + UUID.randomUUID();
        String iam = auth(ACCOUNT, REGION, "iam");
        UserCredentials caller = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), iam, name);
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), iam, name, "blue", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"securityhub:BatchGetAutomationRules",
                "Resource":"arn:aws:securityhub:*:*:automation-rule/*",
                "Condition":{"StringEquals":{"aws:ResourceTag/team":"blue"}}}]}""");
        String signed = auth(caller.accessKeyId(), REGION, "securityhub");

        post("/automationrules/get", "{\"AutomationRulesArns\":[\"" + red + "\"]}", signed).statusCode(403)
                .body(containsString("not authorized to perform: securityhub:BatchGetAutomationRules"));
        post("/automationrules/get", "{\"AutomationRulesArns\":[\"" + blue + "\"]}", signed).statusCode(200)
                .body(containsString(blue));
    }

    private String rule(String authorization, String team) {
        String arn = post("/automationrules/create", """
                {"RuleName":"r","RuleOrder":1,"Description":"d","Tags":{"team":"%s"},
                 "Criteria":{"Title":[{"Value":"none","Comparison":"EQUALS"}]},
                 "Actions":[{"Type":"FINDING_FIELDS_UPDATE","FindingFieldsUpdate":{"Confidence":1}}]}"""
                .formatted(team), authorization).statusCode(200).extract().path("RuleArn");
        cleanup.register(() -> post("/automationrules/delete", "{\"AutomationRulesArns\":[\"" + arn + "\"]}",
                authorization));
        return arn;
    }

    private ValidatableResponse post(String path, String body, String authorization) {
        return given().port(endpoint.getPort()).contentType("application/json")
                .header("Authorization", authorization).body(body).post(path).then();
    }
}
