package io.floci.aws.services.resourcegroupstagging;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.OrganizationsRequests;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.anEmptyMap;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.matchesPattern;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the tagging API reports from a tag policy attached in Organizations, in a management account of this test's
 * own.
 */
@QuarkusTest
class TagPolicyIntegrationTest {

    private static final String MANAGEMENT_ACCOUNT = "555500001919";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void resetState() {
        given().post("/_floci/state/reset").then().statusCode(200);
    }

    @Test
    void theAttachedPolicysRequiredTagsAndComplianceAreReported() {
        tagging("ListRequiredTags", "{}").statusCode(200).body("RequiredTags", empty());

        organizations("CreateOrganization", "{\"FeatureSet\":\"ALL\"}").statusCode(200);
        String root = organizations("ListRoots", "{}").statusCode(200).extract().path("Roots[0].Id");
        organizations("EnablePolicyType", "{\"RootId\":\"" + root + "\",\"PolicyType\":\"TAG_POLICY\"}")
                .statusCode(200);
        String policy = organizations("CreatePolicy", """
                {"Name": "required", "Description": "", "Type": "TAG_POLICY", "Content":
                 "{\\"tags\\":{\\"cost\\":{\\"tag_key\\":{\\"@@assign\\":\\"Cost\\"},\
                 \\"report_required_tag_for\\":{\\"@@assign\\":[\\"s3:bucket\\",\\"ec2:instance\\"]}}}}"}
                """).statusCode(200).extract().path("Policy.PolicySummary.Id");
        organizations("AttachPolicy", "{\"PolicyId\":\"" + policy + "\",\"TargetId\":\"" + root + "\"}")
                .statusCode(200);

        String token = tagging("ListRequiredTags", "{\"MaxResults\":1}")
                .statusCode(200)
                .body("RequiredTags", hasSize(1))
                .body("RequiredTags[0].ResourceType", equalTo("ec2:instance"))
                .extract().path("NextToken");
        tagging("ListRequiredTags", "{\"NextToken\":\"" + token + "\"}")
                .statusCode(200)
                .body("RequiredTags", hasSize(1))
                .body("RequiredTags[0].ResourceType", equalTo("s3:bucket"))
                .body("RequiredTags[0].CloudFormationResourceTypes", contains("AWS::S3::Bucket"))
                .body("RequiredTags[0].ReportingTagKeys", contains("Cost"));
        tagging("ListRequiredTags", "{\"MaxResults\":201}")
                .statusCode(400)
                .body("__type", equalTo("ValidationException"));

        String instance = "arn:aws:ec2:us-east-1:" + MANAGEMENT_ACCOUNT + ":instance/i-1";
        String queue = "arn:aws:sqs:us-east-1:" + MANAGEMENT_ACCOUNT + ":untouched-by-the-policy";
        tagging("TagResources", "{\"ResourceARNList\":[\"" + instance + "\"],\"Tags\":{\"cost\":\"1\"}}")
                .statusCode(200);
        tagging("TagResources", "{\"ResourceARNList\":[\"" + queue + "\"],\"Tags\":{\"a\":\"b\"}}").statusCode(200);
        tagging("GetResources", "{\"IncludeComplianceDetails\":true,\"ExcludeCompliantResources\":true}")
                .statusCode(200).body("ResourceTagMappingList", hasSize(1))
                .body("ResourceTagMappingList[0].ResourceARN", equalTo(instance))
                .body("ResourceTagMappingList[0].ComplianceDetails.ComplianceStatus", equalTo(false))
                .body("ResourceTagMappingList[0].ComplianceDetails.NoncompliantKeys", contains("cost"))
                .body("ResourceTagMappingList[0].ComplianceDetails.KeysWithNoncompliantValues", contains("Cost"))
                .body("ResourceTagMappingList[0].ComplianceDetails.MissingTagKeys", contains("Cost"));
        String details = "ResourceTagMappingList.find { it.ResourceARN == '" + queue + "' }.ComplianceDetails.";
        tagging("GetResources", "{\"IncludeComplianceDetails\":true}").statusCode(200)
                .body(details + "ComplianceStatus", equalTo(true))
                .body(details + "NoncompliantKeys", empty())
                .body(details + "KeysWithNoncompliantValues", empty())
                .body(details + "MissingTagKeys", empty());
        tagging("GetResources", "{\"ExcludeCompliantResources\":true}").statusCode(400)
                .body("__type", equalTo("InvalidParameterException"));

        String groups = "{\"GroupBy\":[\"TARGET_ID\",\"REGION\",\"RESOURCE_TYPE\"]}";
        tagging("GetComplianceSummary", groups).statusCode(400)
                .body("__type", equalTo("ConstraintViolationException"));
        organizations("EnableAWSServiceAccess", "{\"ServicePrincipal\":\"tagpolicies.tag.amazonaws.com\"}")
                .statusCode(200);
        tagging("GetComplianceSummary", groups).statusCode(200).body("SummaryList", hasSize(2))
                .body("SummaryList[0].ResourceType", equalTo("ec2:instance"))
                .body("SummaryList[0].TargetId", equalTo(MANAGEMENT_ACCOUNT))
                .body("SummaryList[0].TargetIdType", equalTo("ACCOUNT"))
                .body("SummaryList[0].Region", equalTo("us-east-1"))
                .body("SummaryList[0].NonCompliantResources", equalTo(1))
                .body("SummaryList[1].NonCompliantResources", equalTo(0));

        String member = organizations("CreateAccount", "{\"AccountName\":\"member\",\"Email\":\"member@example.com\"}")
                .statusCode(200).extract().path("CreateAccountStatus.AccountId");
        for (String id : List.of("i-2", "i-3")) {
            tagging(member, "TagResources",
                    "{\"ResourceARNList\":[\"arn:aws:ec2:us-east-1:" + member + ":instance/" + id
                    + "\"],\"Tags\":{\"cost\":\"1\"}}").statusCode(200);
        }
        tagging("GetComplianceSummary", "{\"GroupBy\":[\"TARGET_ID\"]}").statusCode(200).body("SummaryList", hasSize(2))
                .body("SummaryList.find { it.TargetId == '" + MANAGEMENT_ACCOUNT + "' }.NonCompliantResources",
                        equalTo(1))
                .body("SummaryList.find { it.TargetId == '" + member + "' }.NonCompliantResources", equalTo(2));

        tagging("DescribeReportCreation", "{}").statusCode(200).body("Status", equalTo("NO REPORT"));
        tagging("StartReportCreation", "{\"S3Bucket\":\"tag-report-missing\"}").statusCode(400)
                .body("__type", equalTo("InvalidParameterException"));
        tagging("StartReportCreation", "{\"S3Bucket\":\"No\"}").statusCode(400)
                .body("__type", equalTo("ValidationException"));
        tagging(member, "StartReportCreation", "{\"S3Bucket\":\"tag-reports\"}").statusCode(400)
                .body("__type", equalTo("ConstraintViolationException"));
        String s3 = EnforcementFixtures.auth(MANAGEMENT_ACCOUNT, "us-east-1", "s3");
        given().header("Authorization", s3).put("/tag-reports").then().statusCode(200);
        tagging("StartReportCreation", "{\"S3Bucket\":\"tag-reports\"}").statusCode(200)
                .body("$", anEmptyMap());
        String location = tagging("DescribeReportCreation", "{}").statusCode(200)
                .body("Status", equalTo("SUCCEEDED"))
                .body("S3Location", matchesPattern(
                        "s3://tag-reports/AwsTagPolicies/o-[a-z0-9]+/[0-9-]{10}T[0-9:]{8}Z/report\\.csv"))
                .extract().path("S3Location");
        List<String> lines = given().header("Authorization", s3).get("/" + location.substring("s3://".length()))
                .then().statusCode(200).extract().asString().lines().toList();
        assertEquals("AccountId,Region,ResourceType,ComplianceStatus,NoncompliantKeys,KeysWithNoncompliantValues,"
                + "ResourceARN", lines.getFirst());
        assertTrue(lines.contains(MANAGEMENT_ACCOUNT + ",us-east-1,ec2:instance,FALSE,cost,Cost," + instance));
        assertTrue(lines.contains(member + ",us-east-1,ec2:instance,FALSE,cost,Cost,arn:aws:ec2:us-east-1:" + member
                + ":instance/i-3"));
        assertEquals(5, lines.size());
    }

    private static ValidatableResponse tagging(String action, String body) {
        return tagging(MANAGEMENT_ACCOUNT, action, body);
    }

    private static ValidatableResponse tagging(String account, String action, String body) {
        return given().header("Authorization", EnforcementFixtures.auth(account, "us-east-1", "tagging"))
                .header("X-Amz-Target", "ResourceGroupsTaggingAPI_20170126." + action)
                .contentType("application/x-amz-json-1.1").body(body).post("/").then();
    }

    private static ValidatableResponse organizations(String action, String body) {
        return OrganizationsRequests.request(MANAGEMENT_ACCOUNT, action, body).post("/").then();
    }
}
