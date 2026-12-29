package io.floci.aws.services.securityhub;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.TestAccounts;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.anEmptyMap;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;

/** Insights, custom action targets and automation rules, each account its own. */
@QuarkusTest
class SecurityHubInsightsIntegrationTest {

    private static final String UUID = "[0-9a-f-]{36}";

    private final String account = TestAccounts.randomId();

    @BeforeEach
    void enable() {
        post("/accounts", "{}").statusCode(200);
    }

    @Test
    void anInsightCountsTheFindingsItsFiltersMatch() {
        finding("one", "HIGH", "bucket-a").statusCode(200).body("SuccessCount", equalTo(1));
        finding("two", "HIGH", "bucket-a").statusCode(200);
        finding("three", "HIGH", "bucket-b").statusCode(200);
        finding("four", "LOW", "bucket-a").statusCode(200);
        String arn = post("/insights", """
                {"Name":"severe","GroupByAttribute":"ResourceId",
                 "Filters":{"SeverityLabel":[{"Value":"HIGH","Comparison":"EQUALS"}]}}""").statusCode(200)
                .body("InsightArn", matchesPattern("arn:aws:securityhub:us-east-1:" + account + ":insight/" + account
                        + "/custom/" + UUID)).extract().path("InsightArn");
        post("/insights/get", "{\"InsightArns\":[\"" + arn + "\"]}").statusCode(200)
                .body("Insights", hasSize(1))
                .body("Insights[0].Name", equalTo("severe"))
                .body("Insights[0].Filters.SeverityLabel[0].Value", equalTo("HIGH"))
                .body("NextToken", nullValue());
        signed().get("/insights/results/" + arn).then().statusCode(200)
                .body("InsightResults.InsightArn", equalTo(arn))
                .body("InsightResults.GroupByAttribute", equalTo("ResourceId"))
                .body("InsightResults.ResultValues.GroupByAttributeValue", contains("bucket-a", "bucket-b"))
                .body("InsightResults.ResultValues.Count", contains(2, 1));

        patch("/insights/" + arn, "{\"GroupByAttribute\":\"SeverityLabel\"}").statusCode(200)
                .body("$", anEmptyMap());
        signed().get("/insights/results/" + arn).then().statusCode(200)
                .body("InsightResults.ResultValues.GroupByAttributeValue", contains("HIGH"))
                .body("InsightResults.ResultValues.Count", contains(3));

        signed().delete("/insights/" + arn).then().statusCode(200).body("InsightArn", equalTo(arn));
        String unknown = "Cannot find any insight for the given Arn";
        signed().delete("/insights/" + arn).then().statusCode(404)
                .body("__type", equalTo("ResourceNotFoundException")).body("message", equalTo(unknown));
        signed().get("/insights/results/" + arn).then().statusCode(400)
                .body("__type", equalTo("InvalidInputException")).body("message", equalTo(unknown));
        post("/insights/get", "{}").statusCode(200).body("Insights", empty());
    }

    @Test
    void insightsAreListedInPages() {
        for (String name : new String[] {"a", "b", "c"}) {
            post("/insights", "{\"Name\":\"" + name + "\",\"GroupByAttribute\":\"ResourceId\",\"Filters\":{}}")
                    .statusCode(200);
        }
        String token = post("/insights/get", "{\"MaxResults\":2}").statusCode(200).body("Insights", hasSize(2))
                .extract().path("NextToken");
        post("/insights/get", "{\"MaxResults\":2,\"NextToken\":\"" + token + "\"}").statusCode(200)
                .body("Insights", hasSize(1)).body("NextToken", nullValue());
        post("/actionTargets/get", "{\"NextToken\":\"" + token + "\"}").statusCode(400)
                .body("__type", equalTo("InvalidInputException"));
    }

    @Test
    void anActionTargetIsCreatedChangedAndDeleted() {
        String arn = "arn:aws:securityhub:us-east-1:" + account + ":action/custom/Remediate";
        String target = "{\"Id\":\"Remediate\",\"Name\":\"Fix\",\"Description\":\"before\"}";
        post("/actionTargets", target).statusCode(200).body("ActionTargetArn", equalTo(arn));
        post("/actionTargets", target).statusCode(409).body("__type", equalTo("ResourceConflictException"))
                .body("message", equalTo("Action with Id: Remediate already exists"));
        patch("/actionTargets/" + arn, "{\"Description\":\"after\"}").statusCode(200).body("$", anEmptyMap());
        post("/actionTargets/get", "{\"ActionTargetArns\":[\"" + arn + "\",\"" + arn + "2\"]}").statusCode(200)
                .body("ActionTargets", hasSize(1))
                .body("ActionTargets[0].Name", equalTo("Fix"))
                .body("ActionTargets[0].Description", equalTo("after"));
        signed().delete("/actionTargets/" + arn).then().statusCode(200).body("ActionTargetArn", equalTo(arn));
        signed().delete("/actionTargets/" + arn).then().statusCode(404)
                .body("message", equalTo("Given Arn: " + arn + " does not exist"));
        patch("/actionTargets/" + arn, "{\"Name\":\"n\"}").statusCode(404);
    }

    @Test
    void anAutomationRuleChangesFindingsAsTheyAreImported() {
        String arn = rule("quiet", 5).statusCode(200).body("RuleArn", matchesPattern(
                "arn:aws:securityhub:us-east-1:" + account + ":automation-rule/" + UUID)).extract().path("RuleArn");
        String first = rule("first", 1).statusCode(200).extract().path("RuleArn");
        signed().queryParam("MaxResults", 1).get("/automationrules/list").then().statusCode(200)
                .body("AutomationRulesMetadata", hasSize(1))
                .body("AutomationRulesMetadata[0].Criteria", nullValue())
                .body("NextToken", not(nullValue()));
        signed().get("/automationrules/list").then().statusCode(200)
                .body("AutomationRulesMetadata.RuleArn", containsInAnyOrder(arn, first))
                .body("NextToken", nullValue());
        signed().get("/tags/{arn}", arn).then().statusCode(200).body("Tags.team", equalTo("red"));

        finding("one", "HIGH", "bucket-a").statusCode(200);
        String read = "{\"Filters\":{\"Title\":[{\"Value\":\"one\",\"Comparison\":\"EQUALS\"}]}}";
        post("/findings", read).statusCode(200)
                .body("Findings[0].Workflow.Status", equalTo("SUPPRESSED"))
                .body("Findings[0].Note.Text", equalTo("quiet"));

        patch("/automationrules/update", "{\"UpdateAutomationRulesRequestItems\":[{\"RuleArn\":\"" + arn
                + "\",\"RuleStatus\":\"DISABLED\"},{\"RuleArn\":\"" + arn + "2\"}]}").statusCode(200)
                .body("ProcessedAutomationRules", contains(arn))
                .body("UnprocessedAutomationRules[0].RuleArn", equalTo(arn + "2"))
                .body("UnprocessedAutomationRules[0].ErrorCode", equalTo(404))
                .body("UnprocessedAutomationRules[0].ErrorMessage", equalTo("ResourceNotFoundException"));
        finding("two", "HIGH", "bucket-a").statusCode(200);
        post("/findings", read.replace("one", "two")).statusCode(200)
                .body("Findings[0].Note.Text", equalTo("first"));

        String named = "{\"AutomationRulesArns\":[\"" + arn + "\"]}";
        post("/automationrules/get", named).statusCode(200)
                .body("Rules[0].RuleStatus", equalTo("DISABLED"))
                .body("Rules[0].RuleOrder", equalTo(5))
                .body("Rules[0].Criteria.SeverityLabel[0].Value", equalTo("HIGH"))
                .body("Rules[0].Actions[0].FindingFieldsUpdate.Workflow.Status", equalTo("SUPPRESSED"));
        post("/automationrules/delete", named).statusCode(200)
                .body("ProcessedAutomationRules", contains(arn)).body("UnprocessedAutomationRules", empty());
        post("/automationrules/delete", named).statusCode(200)
                .body("ProcessedAutomationRules", empty())
                .body("UnprocessedAutomationRules.RuleArn", contains(arn));
        signed().get("/tags/{arn}", arn).then().statusCode(404);
    }

    @Test
    void anAccountWithoutSecurityHubIsRefused() {
        String other = EnforcementFixtures.auth(TestAccounts.randomId(), "securityhub");
        for (String path : new String[] {"/insights/get", "/actionTargets/get", "/automationrules/get"}) {
            given().contentType("application/json").header("Authorization", other)
                    .body("{\"AutomationRulesArns\":[\"a\"]}").post(path)
                    .then().statusCode(401).body("__type", equalTo("InvalidAccessException"));
        }
    }

    private ValidatableResponse rule(String name, int order) {
        return post("/automationrules/create", """
                {"RuleName":"%1$s","RuleOrder":%2$d,"Description":"d","Tags":{"team":"red"},
                 "Criteria":{"SeverityLabel":[{"Value":"HIGH","Comparison":"EQUALS"}]},
                 "Actions":[{"Type":"FINDING_FIELDS_UPDATE","FindingFieldsUpdate":{
                  "Workflow":{"Status":"SUPPRESSED"},"Note":{"Text":"%1$s","UpdatedBy":"rule"}}}]}"""
                .formatted(name, order));
    }

    private ValidatableResponse finding(String id, String severity, String resource) {
        return post("/findings/import", """
                {"Findings":[{"SchemaVersion":"2018-10-08","Id":"%1$s","Title":"%1$s","Description":"d",
                 "ProductArn":"arn:aws:securityhub:us-east-1:%2$s:product/%2$s/default","GeneratorId":"tests",
                 "AwsAccountId":"%2$s","Types":["Software and Configuration Checks"],
                 "CreatedAt":"2026-01-01T00:00:00Z","UpdatedAt":"2026-01-01T00:00:00Z",
                 "Severity":{"Label":"%3$s"},"Resources":[{"Type":"AwsS3Bucket","Id":"%4$s"}]}]}"""
                .formatted(id, account, severity, resource));
    }

    private ValidatableResponse post(String path, String body) {
        return signed().body(body).post(path).then();
    }

    private ValidatableResponse patch(String path, String body) {
        return signed().body(body).patch(path).then();
    }

    private RequestSpecification signed() {
        return given().contentType("application/json")
                .header("Authorization", EnforcementFixtures.auth(account, "securityhub"));
    }
}
