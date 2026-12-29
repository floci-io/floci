package io.floci.aws.services.wafv2;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.UUID;

import static io.floci.aws.testing.WafV2Requests.waf;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;

/**
 * WAF v2 management-plane flow over the AWS JSON 1.1 wire protocol: IP set + Web ACL
 * lifecycle, LockToken optimistic concurrency, association guards, and CLOUDFRONT vs
 * REGIONAL scope isolation.
 */
@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class WafV2IntegrationTest {

    private static final String CT = "application/x-amz-json-1.1";
    private static final String PREFIX = "AWSWAF_20190729.";
    private static final String API_RESOURCE_ARN =
            "arn:aws:apigateway:us-east-1::/restapis/floci-waf-test/stages/prod";
    private static final String LOG_DESTINATION_ARN =
            "arn:aws:firehose:us-east-1:000000000000:deliverystream/aws-waf-logs-test";
    private static final String VISIBILITY = "\"VisibilityConfig\":{\"SampledRequestsEnabled\":false,"
            + "\"CloudWatchMetricsEnabled\":false,\"MetricName\":\"m\"}";
    private static final String IN_USE_MESSAGE = "AWS WAF couldn\u2019t perform the operation because your resource "
            + "is being used by another resource or it\u2019s associated with another resource.";
    private static final String IP_SET_MEMBERS = "\"IPAddressVersion\":\"IPV4\",\"Addresses\":[\"192.0.2.0/24\"]";
    private static final String REGEX_SET_MEMBERS = "\"RegularExpressionList\":[{\"RegexString\":\"^a\"}]";

    private static String ipSetId;
    private static String ipSetArn;
    private static String webAclId;
    private static String webAclArn;
    private static String webAclLockToken;

    @BeforeAll
    static void configure() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    private static Response call(String action, String body) {
        return given().contentType(CT).header("X-Amz-Target", PREFIX + action)
                .body(body).when().post("/");
    }

    @Test
    @Order(1)
    void createIpSet() {
        Response resp = call("CreateIPSet",
                "{\"Name\":\"floci-waf-ips\",\"Scope\":\"REGIONAL\",\"IPAddressVersion\":\"IPV4\","
                        + "\"Addresses\":[\"10.0.0.0/24\",\"192.168.0.0/16\"]}");
        resp.then().statusCode(200)
                .body("Summary.Id", notNullValue())
                .body("Summary.LockToken", notNullValue());
        ipSetId = resp.jsonPath().getString("Summary.Id");
        ipSetArn = resp.jsonPath().getString("Summary.ARN");
    }

    @Test
    @Order(2)
    void duplicateIpSetNameFails() {
        call("CreateIPSet",
                "{\"Name\":\"floci-waf-ips\",\"Scope\":\"REGIONAL\",\"IPAddressVersion\":\"IPV4\","
                        + "\"Addresses\":[\"10.0.0.0/24\"]}")
                .then().statusCode(400)
                .body("__type", equalTo("WAFDuplicateItemException"));
    }

    @Test
    @Order(3)
    void createWebAcl() {
        Response resp = call("CreateWebACL",
                "{\"Name\":\"floci-waf-acl\",\"Scope\":\"REGIONAL\","
                        + "\"DefaultAction\":{\"Allow\":{}},"
                        + "\"VisibilityConfig\":{\"SampledRequestsEnabled\":true,"
                        + "\"CloudWatchMetricsEnabled\":true,\"MetricName\":\"acl\"},"
                        + "\"Rules\":[{\"Name\":\"iprule\",\"Priority\":1,"
                        + "\"Statement\":{\"IPSetReferenceStatement\":{\"ARN\":\"" + ipSetArn + "\"}},"
                        + "\"Action\":{\"Block\":{}},"
                        + "\"VisibilityConfig\":{\"SampledRequestsEnabled\":true,"
                        + "\"CloudWatchMetricsEnabled\":true,\"MetricName\":\"iprule\"}}]}");
        resp.then().statusCode(200)
                .body("Summary.Id", notNullValue())
                .body("Summary.ARN", notNullValue())
                .body("Summary.LockToken", notNullValue());
        webAclId = resp.jsonPath().getString("Summary.Id");
        webAclArn = resp.jsonPath().getString("Summary.ARN");
    }

    @Test
    @Order(4)
    void getWebAcl() {
        Response resp = call("GetWebACL",
                "{\"Name\":\"floci-waf-acl\",\"Scope\":\"REGIONAL\",\"Id\":\"" + webAclId + "\"}");
        resp.then().statusCode(200)
                .body("WebACL.Name", equalTo("floci-waf-acl"))
                .body("WebACL.Rules[0].Statement.IPSetReferenceStatement.ARN", equalTo(ipSetArn))
                .body("WebACL.DefaultAction.Allow", notNullValue())
                .body("LockToken", notNullValue());
        webAclLockToken = resp.jsonPath().getString("LockToken");
    }

    @Test
    @Order(5)
    void getWebAclUsesArnEvenWhenIdDisagrees() {
        String unknownId = UUID.randomUUID().toString();
        String request = """
                {"Name":"floci-waf-acl","Scope":"REGIONAL","Id":"%s","ARN":"%s"}
                """;
        waf("GetWebACL", request.formatted(unknownId, webAclArn)).statusCode(200)
                .body("WebACL.Id", equalTo(webAclId))
                .body("LockToken", equalTo(webAclLockToken));
        waf("GetWebACL", request.formatted(webAclId, webAclArn.replace(webAclId, unknownId))).statusCode(400)
                .body("__type", equalTo("WAFNonexistentItemException"))
                .body("message", equalTo("AWS WAF couldn’t perform the operation because your resource doesn’t exist."));
    }

    @Test
    @Order(5)
    void getWebAclRejectsIpSetArnWithWebAclNameAndId() {
        String arn = webAclArn.replace("/webacl/", "/ipset/");
        waf("GetWebACL", "{\"ARN\":\"" + arn + "\"}").statusCode(400)
                .body("__type", equalTo("AccessDeniedException"))
                .body("message", equalTo("Invalid ARN provided for GetWebACLRequest " + arn));
    }

    @Test
    @Order(5)
    void getWebAclWithWrongNameReturnsNonexistentItem() {
        call("GetWebACL",
                "{\"Name\":\"wrong-name\",\"Scope\":\"REGIONAL\",\"Id\":\"" + webAclId + "\"}")
                .then().statusCode(400)
                .body("__type", equalTo("WAFNonexistentItemException"));
    }

    @Test
    @Order(6)
    void getWebAclWithoutNameReturnsInvalidParameter() {
        call("GetWebACL", "{\"Scope\":\"REGIONAL\",\"Id\":\"" + webAclId + "\"}")
                .then().statusCode(400)
                .body("__type", equalTo("WAFInvalidParameterException"));
    }

    @Test
    @Order(7)
    void updateWebAclWithWrongNameDoesNotMutate() {
        call("UpdateWebACL",
                "{\"Name\":\"wrong-name\",\"Scope\":\"REGIONAL\",\"Id\":\"" + webAclId + "\","
                        + "\"LockToken\":\"" + webAclLockToken + "\",\"Description\":\"must-not-apply\","
                        + "\"VisibilityConfig\":{\"SampledRequestsEnabled\":true,"
                        + "\"CloudWatchMetricsEnabled\":true,\"MetricName\":\"acl\"}}")
                .then().statusCode(400)
                .body("__type", equalTo("WAFNonexistentItemException"));

        call("GetWebACL",
                "{\"Name\":\"floci-waf-acl\",\"Scope\":\"REGIONAL\",\"Id\":\"" + webAclId + "\"}")
                .then().statusCode(200)
                .body("WebACL.Description", not(equalTo("must-not-apply")));
    }

    @Test
    @Order(8)
    void deleteWebAclWithWrongNameDoesNotDelete() {
        call("DeleteWebACL",
                "{\"Name\":\"wrong-name\",\"Scope\":\"REGIONAL\",\"Id\":\"" + webAclId + "\","
                        + "\"LockToken\":\"" + webAclLockToken + "\"}")
                .then().statusCode(400)
                .body("__type", equalTo("WAFNonexistentItemException"));

        call("GetWebACL",
                "{\"Name\":\"floci-waf-acl\",\"Scope\":\"REGIONAL\",\"Id\":\"" + webAclId + "\"}")
                .then().statusCode(200);
    }

    @Test
    @Order(9)
    void updateWebAclRotatesLockToken() {
        Response resp = call("UpdateWebACL",
                "{\"Name\":\"floci-waf-acl\",\"Scope\":\"REGIONAL\",\"Id\":\"" + webAclId + "\","
                        + "\"LockToken\":\"" + webAclLockToken + "\","
                        + "\"Description\":\"updated\","
                        + "\"DefaultAction\":{\"Block\":{}},"
                        + "\"VisibilityConfig\":{\"SampledRequestsEnabled\":true,"
                        + "\"CloudWatchMetricsEnabled\":true,\"MetricName\":\"acl\"}}");
        resp.then().statusCode(200).body("NextLockToken", notNullValue());
        String next = resp.jsonPath().getString("NextLockToken");
        Assertions.assertNotEquals(webAclLockToken, next);
    }

    @Test
    @Order(10)
    void staleLockTokenUpdateFails() {
        // webAclLockToken is now stale after the previous update.
        call("UpdateWebACL",
                "{\"Name\":\"floci-waf-acl\",\"Scope\":\"REGIONAL\",\"Id\":\"" + webAclId + "\","
                        + "\"LockToken\":\"" + webAclLockToken + "\","
                        + "\"DefaultAction\":{\"Allow\":{}},"
                        + "\"VisibilityConfig\":{\"SampledRequestsEnabled\":true,"
                        + "\"CloudWatchMetricsEnabled\":true,\"MetricName\":\"acl\"}}")
                .then().statusCode(400)
                .body("__type", equalTo("WAFOptimisticLockException"));
    }

    @Test
    @Order(11)
    void associateAndQuery() {
        call("AssociateWebACL",
                "{\"WebACLArn\":\"" + webAclArn + "\",\"ResourceArn\":\"" + API_RESOURCE_ARN + "\"}")
                .then().statusCode(200);

        call("GetWebACLForResource", "{\"ResourceArn\":\"" + API_RESOURCE_ARN + "\"}")
                .then().statusCode(200)
                .body("WebACL.Id", equalTo(webAclId));

        call("ListResourcesForWebACL", "{\"WebACLArn\":\"" + webAclArn + "\"}")
                .then().statusCode(200)
                .body("ResourceArns", hasSize(1))
                .body("ResourceArns[0]", equalTo(API_RESOURCE_ARN));
    }

    @Test
    @Order(12)
    void deleteWebAclWhileAssociatedFails() {
        String lockToken = call("GetWebACL",
                "{\"Name\":\"floci-waf-acl\",\"Scope\":\"REGIONAL\",\"Id\":\"" + webAclId + "\"}")
                .jsonPath().getString("LockToken");
        call("DeleteWebACL",
                "{\"Name\":\"floci-waf-acl\",\"Scope\":\"REGIONAL\",\"Id\":\"" + webAclId + "\","
                        + "\"LockToken\":\"" + lockToken + "\"}")
                .then().statusCode(400)
                .body("__type", equalTo("WAFAssociatedItemException"));
    }

    @Test
    @Order(13)
    void cloudfrontScopeIsolatedFromRegional() {
        // Same Name in CLOUDFRONT scope must not collide with the REGIONAL IP set.
        call("CreateIPSet",
                "{\"Name\":\"floci-waf-ips\",\"Scope\":\"CLOUDFRONT\",\"IPAddressVersion\":\"IPV4\","
                        + "\"Addresses\":[\"172.16.0.0/12\"]}")
                .then().statusCode(200);

        call("ListIPSets", "{\"Scope\":\"CLOUDFRONT\"}")
                .then().statusCode(200)
                .body("IPSets.find { it.Name == 'floci-waf-ips' }.ARN", not(equalTo(ipSetArn)));
    }

    @Test
    @Order(14)
    void wrongNamesAreRejectedForAllResourceTypes() {
        call("GetIPSet",
                "{\"Name\":\"wrong-name\",\"Scope\":\"REGIONAL\",\"Id\":\"" + ipSetId + "\"}")
                .then().statusCode(400).body("__type", equalTo("WAFNonexistentItemException"));

        String ipLock = call("GetIPSet",
                "{\"Name\":\"floci-waf-ips\",\"Scope\":\"REGIONAL\",\"Id\":\"" + ipSetId + "\"}")
                .then().statusCode(200).extract().jsonPath().getString("LockToken");
        String ipUpdate = "\"Scope\":\"REGIONAL\",\"Id\":\"" + ipSetId + "\","
                + "\"Description\":\"must-not-apply\",\"Addresses\":[\"10.0.0.1/32\"],"
                + "\"LockToken\":\"" + ipLock + "\"";
        call("UpdateIPSet", "{\"Name\":\"wrong-name\"," + ipUpdate + "}")
                .then().statusCode(400).body("__type", equalTo("WAFNonexistentItemException"));
        call("UpdateIPSet", "{" + ipUpdate + "}")
                .then().statusCode(400).body("__type", equalTo("WAFInvalidParameterException"));
        call("DeleteIPSet", "{\"Name\":\"wrong-name\",\"Scope\":\"REGIONAL\",\"Id\":\""
                + ipSetId + "\",\"LockToken\":\"" + ipLock + "\"}")
                .then().statusCode(400).body("__type", equalTo("WAFNonexistentItemException"));
        call("DeleteIPSet", "{\"Scope\":\"REGIONAL\",\"Id\":\"" + ipSetId
                + "\",\"LockToken\":\"" + ipLock + "\"}")
                .then().statusCode(400).body("__type", equalTo("WAFInvalidParameterException"));
        call("GetIPSet", "{\"Name\":\"floci-waf-ips\",\"Scope\":\"REGIONAL\",\"Id\":\""
                + ipSetId + "\"}").then().statusCode(200).body("LockToken", equalTo(ipLock));

        String regexId = call("CreateRegexPatternSet",
                "{\"Name\":\"floci-waf-regex\",\"Scope\":\"REGIONAL\","
                        + "\"RegularExpressionList\":[{\"RegexString\":\"foo\"}]}")
                .then().statusCode(200).extract().jsonPath().getString("Summary.Id");
        String regexLock = call("GetRegexPatternSet",
                "{\"Name\":\"floci-waf-regex\",\"Scope\":\"REGIONAL\",\"Id\":\"" + regexId + "\"}")
                .then().statusCode(200).extract().jsonPath().getString("LockToken");
        String ruleGroupId = call("CreateRuleGroup",
                "{\"Name\":\"floci-waf-rules\",\"Scope\":\"REGIONAL\",\"Capacity\":1,\"Rules\":[]}")
                .then().statusCode(200).extract().jsonPath().getString("Summary.Id");
        String ruleGroupLock = call("GetRuleGroup",
                "{\"Name\":\"floci-waf-rules\",\"Scope\":\"REGIONAL\",\"Id\":\"" + ruleGroupId + "\"}")
                .then().statusCode(200).extract().jsonPath().getString("LockToken");

        call("GetRegexPatternSet",
                "{\"Name\":\"wrong-name\",\"Scope\":\"REGIONAL\",\"Id\":\"" + regexId + "\"}")
                .then().statusCode(400).body("__type", equalTo("WAFNonexistentItemException"));
        call("GetRuleGroup",
                "{\"Name\":\"wrong-name\",\"Scope\":\"REGIONAL\",\"Id\":\"" + ruleGroupId + "\"}")
                .then().statusCode(400).body("__type", equalTo("WAFNonexistentItemException"));

        String regexUpdate = "\"Scope\":\"REGIONAL\",\"Id\":\"" + regexId + "\","
                + "\"Description\":\"must-not-apply\",\"RegularExpressionList\":[{\"RegexString\":\"bar\"}],"
                + "\"LockToken\":\"" + regexLock + "\"";
        call("UpdateRegexPatternSet", "{\"Name\":\"wrong-name\"," + regexUpdate + "}")
                .then().statusCode(400).body("__type", equalTo("WAFNonexistentItemException"));
        call("UpdateRegexPatternSet", "{" + regexUpdate + "}")
                .then().statusCode(400).body("__type", equalTo("WAFInvalidParameterException"));
        call("DeleteRegexPatternSet", "{\"Name\":\"wrong-name\",\"Scope\":\"REGIONAL\",\"Id\":\""
                + regexId + "\",\"LockToken\":\"" + regexLock + "\"}")
                .then().statusCode(400).body("__type", equalTo("WAFNonexistentItemException"));
        call("DeleteRegexPatternSet", "{\"Scope\":\"REGIONAL\",\"Id\":\"" + regexId
                + "\",\"LockToken\":\"" + regexLock + "\"}")
                .then().statusCode(400).body("__type", equalTo("WAFInvalidParameterException"));
        call("GetRegexPatternSet", "{\"Name\":\"floci-waf-regex\",\"Scope\":\"REGIONAL\",\"Id\":\""
                + regexId + "\"}").then().statusCode(200).body("LockToken", equalTo(regexLock));

        String ruleGroupUpdate = "\"Scope\":\"REGIONAL\",\"Id\":\"" + ruleGroupId + "\","
                + "\"Rules\":[],\"LockToken\":\"" + ruleGroupLock + "\"";
        call("UpdateRuleGroup", "{\"Name\":\"wrong-name\"," + ruleGroupUpdate + "}")
                .then().statusCode(400).body("__type", equalTo("WAFNonexistentItemException"));
        call("UpdateRuleGroup", "{" + ruleGroupUpdate + "}")
                .then().statusCode(400).body("__type", equalTo("WAFInvalidParameterException"));
        call("DeleteRuleGroup", "{\"Name\":\"wrong-name\",\"Scope\":\"REGIONAL\",\"Id\":\""
                + ruleGroupId + "\",\"LockToken\":\"" + ruleGroupLock + "\"}")
                .then().statusCode(400).body("__type", equalTo("WAFNonexistentItemException"));
        call("DeleteRuleGroup", "{\"Scope\":\"REGIONAL\",\"Id\":\"" + ruleGroupId
                + "\",\"LockToken\":\"" + ruleGroupLock + "\"}")
                .then().statusCode(400).body("__type", equalTo("WAFInvalidParameterException"));
        call("GetRuleGroup", "{\"Name\":\"floci-waf-rules\",\"Scope\":\"REGIONAL\",\"Id\":\""
                + ruleGroupId + "\"}").then().statusCode(200).body("LockToken", equalTo(ruleGroupLock));
    }

    @Test
    @Order(15)
    void tagResourcePersistsTagsForIpSet() {
        call("TagResource",
                "{\"ResourceARN\":\"" + ipSetArn + "\",\"Tags\":[{\"Key\":\"env\",\"Value\":\"test\"},"
                        + "{\"Key\":\"team\",\"Value\":\"waf\"}]}")
                .then().statusCode(200);

        call("ListTagsForResource", "{\"ResourceARN\":\"" + ipSetArn + "\"}")
                .then().statusCode(200)
                .body("TagInfoForResource.ResourceARN", equalTo(ipSetArn))
                .body("TagInfoForResource.TagList", hasSize(2))
                .body("TagInfoForResource.TagList.find { it.Key == 'env' }.Value", equalTo("test"))
                .body("TagInfoForResource.TagList.find { it.Key == 'team' }.Value", equalTo("waf"));

        call("UntagResource", "{\"ResourceARN\":\"" + ipSetArn + "\",\"TagKeys\":[\"team\"]}")
                .then().statusCode(200);

        call("ListTagsForResource", "{\"ResourceARN\":\"" + ipSetArn + "\"}")
                .then().statusCode(200)
                .body("TagInfoForResource.TagList", hasSize(1))
                .body("TagInfoForResource.TagList[0].Key", equalTo("env"));
    }

    @Test
    @Order(16)
    void tagResourcePersistsTagsForWebAcl() {
        call("TagResource",
                "{\"ResourceARN\":\"" + webAclArn + "\",\"Tags\":[{\"Key\":\"owner\",\"Value\":\"floci\"}]}")
                .then().statusCode(200);

        call("ListTagsForResource", "{\"ResourceARN\":\"" + webAclArn + "\"}")
                .then().statusCode(200)
                .body("TagInfoForResource.TagList", hasSize(1))
                .body("TagInfoForResource.TagList[0].Key", equalTo("owner"))
                .body("TagInfoForResource.TagList[0].Value", equalTo("floci"));

        call("TagResource",
                "{\"ResourceARN\":\"" + webAclArn + "\",\"Tags\":[{\"Key\":\"owner\",\"Value\":\"floci-team\"}]}")
                .then().statusCode(200);

        call("ListTagsForResource", "{\"ResourceARN\":\"" + webAclArn + "\"}")
                .then().statusCode(200)
                .body("TagInfoForResource.TagList", hasSize(1))
                .body("TagInfoForResource.TagList[0].Value", equalTo("floci-team"));

        call("UntagResource", "{\"ResourceARN\":\"" + webAclArn + "\",\"TagKeys\":[\"owner\"]}")
                .then().statusCode(200);

        call("ListTagsForResource", "{\"ResourceARN\":\"" + webAclArn + "\"}")
                .then().statusCode(200)
                .body("TagInfoForResource.TagList", hasSize(0));
    }

    @Test
    @Order(17)
    void tagResourcePersistsTagsForRegexPatternSet() {
        Response created = call("CreateRegexPatternSet",
                "{\"Name\":\"floci-tagged-regex\",\"Scope\":\"REGIONAL\",\"RegularExpressionList\":[]}");
        created.then().statusCode(200);
        String arn = created.jsonPath().getString("Summary.ARN");
        String id = created.jsonPath().getString("Summary.Id");

        assertTagAndUntagRoundTrip(arn);

        String lockToken = call("GetRegexPatternSet",
                "{\"Name\":\"floci-tagged-regex\",\"Scope\":\"REGIONAL\",\"Id\":\"" + id + "\"}")
                .then().statusCode(200).extract().jsonPath().getString("LockToken");
        call("DeleteRegexPatternSet",
                "{\"Name\":\"floci-tagged-regex\",\"Scope\":\"REGIONAL\",\"Id\":\"" + id
                        + "\",\"LockToken\":\"" + lockToken + "\"}")
                .then().statusCode(200);
    }

    @Test
    @Order(18)
    void tagResourcePersistsTagsForRuleGroup() {
        Response created = call("CreateRuleGroup",
                "{\"Name\":\"floci-tagged-rules\",\"Scope\":\"REGIONAL\",\"Capacity\":1,\"Rules\":[]}");
        created.then().statusCode(200);
        String arn = created.jsonPath().getString("Summary.ARN");
        String id = created.jsonPath().getString("Summary.Id");

        assertTagAndUntagRoundTrip(arn);

        String lockToken = call("GetRuleGroup",
                "{\"Name\":\"floci-tagged-rules\",\"Scope\":\"REGIONAL\",\"Id\":\"" + id + "\"}")
                .then().statusCode(200).extract().jsonPath().getString("LockToken");
        call("DeleteRuleGroup",
                "{\"Name\":\"floci-tagged-rules\",\"Scope\":\"REGIONAL\",\"Id\":\"" + id
                        + "\",\"LockToken\":\"" + lockToken + "\"}")
                .then().statusCode(200);
    }

    private static void assertTagAndUntagRoundTrip(String arn) {
        call("TagResource", "{\"ResourceARN\":\"" + arn
                + "\",\"Tags\":[{\"Key\":\"env\",\"Value\":\"test\"},{\"Key\":\"team\",\"Value\":\"waf\"}]}")
                .then().statusCode(200);

        call("ListTagsForResource", "{\"ResourceARN\":\"" + arn + "\"}")
                .then().statusCode(200)
                .body("TagInfoForResource.ResourceARN", equalTo(arn))
                .body("TagInfoForResource.TagList", hasSize(2))
                .body("TagInfoForResource.TagList.find { it.Key == 'env' }.Value", equalTo("test"))
                .body("TagInfoForResource.TagList.find { it.Key == 'team' }.Value", equalTo("waf"));

        call("UntagResource", "{\"ResourceARN\":\"" + arn + "\",\"TagKeys\":[\"team\"]}")
                .then().statusCode(200);

        call("ListTagsForResource", "{\"ResourceARN\":\"" + arn + "\"}")
                .then().statusCode(200)
                .body("TagInfoForResource.TagList", hasSize(1))
                .body("TagInfoForResource.TagList[0].Key", equalTo("env"));
    }

    @Test
    @Order(19)
    void putLoggingConfigurationForExistingWebAclSucceeds() {
        call("PutLoggingConfiguration",
                "{\"LoggingConfiguration\":{\"ResourceArn\":\"" + webAclArn + "\","
                        + "\"LogDestinationConfigs\":[\"" + LOG_DESTINATION_ARN + "\"]}}")
                .then().statusCode(200)
                .body("LoggingConfiguration.ResourceArn", equalTo(webAclArn))
                .body("LoggingConfiguration.LogDestinationConfigs[0]", equalTo(LOG_DESTINATION_ARN));

        call("GetLoggingConfiguration", "{\"ResourceArn\":\"" + webAclArn + "\"}")
                .then().statusCode(200)
                .body("LoggingConfiguration.ResourceArn", equalTo(webAclArn));

        call("DeleteLoggingConfiguration", "{\"ResourceArn\":\"" + webAclArn + "\"}")
                .then().statusCode(200);
    }

    @Test
    @Order(20)
    void teardown() {
        call("DisassociateWebACL", "{\"ResourceArn\":\"" + API_RESOURCE_ARN + "\"}")
                .then().statusCode(200);
        String lockToken = call("GetWebACL",
                "{\"Name\":\"floci-waf-acl\",\"Scope\":\"REGIONAL\",\"Id\":\"" + webAclId + "\"}")
                .jsonPath().getString("LockToken");
        call("DeleteWebACL",
                "{\"Name\":\"floci-waf-acl\",\"Scope\":\"REGIONAL\",\"Id\":\"" + webAclId + "\","
                        + "\"LockToken\":\"" + lockToken + "\"}")
                .then().statusCode(200);

        String ipLock = call("GetIPSet",
                "{\"Name\":\"floci-waf-ips\",\"Scope\":\"REGIONAL\",\"Id\":\"" + ipSetId + "\"}")
                .jsonPath().getString("LockToken");
        call("DeleteIPSet",
                "{\"Name\":\"floci-waf-ips\",\"Scope\":\"REGIONAL\",\"Id\":\"" + ipSetId + "\","
                        + "\"LockToken\":\"" + ipLock + "\"}")
                .then().statusCode(200);
    }

    @Test
    @Order(21)
    void getMissingWebAclReturnsNonexistentItem() {
        call("GetWebACL",
                "{\"Name\":\"nope\",\"Scope\":\"REGIONAL\",\"Id\":\"00000000-0000-0000-0000-000000000000\"}")
                .then().statusCode(400)
                .body("__type", equalTo("WAFNonexistentItemException"));
    }

    @Test
    @Order(22)
    void arnLookupsOnMissingResourcesReturnNonexistentItemAs400() {
        String missingArn = "arn:aws:wafv2:us-east-1:000000000000:regional/webacl/nope/"
                + "00000000-0000-0000-0000-000000000000";

        call("GetLoggingConfiguration", "{\"ResourceArn\":\"" + missingArn + "\"}")
                .then().statusCode(400)
                .body("__type", equalTo("WAFNonexistentItemException"));

        call("GetPermissionPolicy", "{\"ResourceArn\":\"" + missingArn + "\"}")
                .then().statusCode(400)
                .body("__type", equalTo("WAFNonexistentItemException"));

        call("ListTagsForResource", "{\"ResourceARN\":\"" + missingArn + "\"}")
                .then().statusCode(400)
                .body("__type", equalTo("WAFNonexistentItemException"));

        call("AssociateWebACL", "{\"WebACLArn\":\"" + missingArn + "\","
                + "\"ResourceArn\":\"arn:aws:elasticloadbalancing:us-east-1:000000000000:loadbalancer/app/x/y\"}")
                .then().statusCode(400)
                .body("__type", equalTo("WAFNonexistentItemException"));
    }

    @Test
    @Order(23)
    void putLoggingConfigurationForMissingWebAclDoesNotPersist() {
        String missingArn = "arn:aws:wafv2:us-east-1:000000000000:regional/webacl/nope/" + UUID.randomUUID();

        call("PutLoggingConfiguration",
                "{\"LoggingConfiguration\":{\"ResourceArn\":\"" + missingArn + "\","
                        + "\"LogDestinationConfigs\":[\"" + LOG_DESTINATION_ARN + "\"]}}")
                .then().statusCode(400)
                .body("__type", equalTo("WAFNonexistentItemException"));

        call("GetLoggingConfiguration", "{\"ResourceArn\":\"" + missingArn + "\"}")
                .then().statusCode(400)
                .body("__type", equalTo("WAFNonexistentItemException"));
    }

    @Test
    @Order(24)
    void getWebAclReturnsDataProtectionConfig() {
        String visibility = "\"VisibilityConfig\":{\"SampledRequestsEnabled\":true,"
                + "\"CloudWatchMetricsEnabled\":true,\"MetricName\":\"dp\"}";
        String protection = "\"DataProtectionConfig\":{\"DataProtections\":[{\"Field\":"
                + "{\"FieldType\":\"SINGLE_HEADER\",\"FieldKeys\":[\"authorization\"]},\"Action\":\"HASH\"}]}";
        Response created = call("CreateWebACL",
                "{\"Name\":\"floci-waf-dp\",\"Scope\":\"REGIONAL\",\"DefaultAction\":{\"Allow\":{}},"
                        + visibility + "," + protection + "}");
        created.then().statusCode(200);
        String key = "\"Name\":\"floci-waf-dp\",\"Scope\":\"REGIONAL\",\"Id\":\""
                + created.jsonPath().getString("Summary.Id") + "\"";

        call("GetWebACL", "{" + key + "}")
                .then().statusCode(200)
                .body("WebACL.DataProtectionConfig.DataProtections[0].Field.FieldKeys[0]", equalTo("authorization"))
                .body("WebACL.DataProtectionConfig.DataProtections[0].Action", equalTo("HASH"));

        call("DeleteWebACL", "{" + key + ",\"LockToken\":\""
                + created.jsonPath().getString("Summary.LockToken") + "\"}")
                .then().statusCode(200);
    }

    @Test
    @Order(25)
    void webAclKeepsEveryConfigurationMember() {
        String base = "\"DefaultAction\":{\"Allow\":{}},\"VisibilityConfig\":{\"SampledRequestsEnabled\":true,"
                + "\"CloudWatchMetricsEnabled\":true,\"MetricName\":\"cfg\"}";
        String application = "\"ApplicationConfig\":{\"Attributes\":[{\"Name\":\"category\",\"Values\":[\"retail\"]}]}";
        Response created = call("CreateWebACL",
                "{\"Name\":\"floci-waf-cfg\",\"Scope\":\"REGIONAL\"," + base + "," + application + ","
                        + "\"OnSourceDDoSProtectionConfig\":{\"ALBLowReputationMode\":\"ALWAYS_ON\"},"
                        + "\"MonetizationConfig\":{\"CurrencyMode\":\"TEST\"},"
                        + "\"AnalyticsConfig\":{\"Mode\":\"CROSS_REGION\"}}");
        created.then().statusCode(200);
        String key = "\"Name\":\"floci-waf-cfg\",\"Scope\":\"REGIONAL\",\"Id\":\""
                + created.jsonPath().getString("Summary.Id") + "\"";

        Response read = call("GetWebACL", "{" + key + "}");
        read.then().statusCode(200)
                .body("WebACL.ApplicationConfig.Attributes[0].Values[0]", equalTo("retail"))
                .body("WebACL.OnSourceDDoSProtectionConfig.ALBLowReputationMode", equalTo("ALWAYS_ON"))
                .body("WebACL.MonetizationConfig.CurrencyMode", equalTo("TEST"))
                .body("WebACL.AnalyticsConfig.Mode", equalTo("CROSS_REGION"));

        Response updated = call("UpdateWebACL", "{" + key + "," + base + ","
                + "\"OnSourceDDoSProtectionConfig\":{\"ALBLowReputationMode\":\"ACTIVE_UNDER_DDOS\"},"
                + "\"MonetizationConfig\":{\"CurrencyMode\":\"REAL\"},"
                + "\"AnalyticsConfig\":{\"Mode\":\"DISABLED\"},"
                + "\"LockToken\":\"" + read.jsonPath().getString("LockToken") + "\"}");
        updated.then().statusCode(200);

        call("GetWebACL", "{" + key + "}")
                .then().statusCode(200)
                .body("WebACL.ApplicationConfig.Attributes[0].Values[0]", equalTo("retail"))
                .body("WebACL.OnSourceDDoSProtectionConfig.ALBLowReputationMode", equalTo("ACTIVE_UNDER_DDOS"))
                .body("WebACL.MonetizationConfig.CurrencyMode", equalTo("REAL"))
                .body("WebACL.AnalyticsConfig.Mode", equalTo("DISABLED"));

        String lockToken = updated.jsonPath().getString("NextLockToken");
        call("UpdateWebACL", "{" + key + "," + base + "," + application.replace("retail", "media") + ","
                + "\"LockToken\":\"" + lockToken + "\"}")
                .then().statusCode(400)
                .body("__type", equalTo("WAFInvalidParameterException"));

        Response resent = call("UpdateWebACL", "{" + key + "," + base + "," + application + ","
                + "\"LockToken\":\"" + lockToken + "\"}");
        resent.then().statusCode(200);

        call("GetWebACL", "{" + key + "}")
                .then().statusCode(200)
                .body("WebACL.ApplicationConfig.Attributes[0].Values[0]", equalTo("retail"))
                .body("WebACL", not(hasKey("OnSourceDDoSProtectionConfig")))
                .body("WebACL", not(hasKey("MonetizationConfig")))
                .body("WebACL", not(hasKey("AnalyticsConfig")));

        call("DeleteWebACL", "{" + key + ",\"LockToken\":\""
                + resent.jsonPath().getString("NextLockToken") + "\"}")
                .then().statusCode(200);
    }

    @ParameterizedTest
    @ValueSource(strings = {"IPSet", "RegexPatternSet", "RuleGroup"})
    @Order(26)
    void deletingAResourceAWebAclReferencesIsRefused(String type) {
        Created referenced = create(type, members(type));
        String action = "RuleGroup".equals(type) ? "OverrideAction\":{\"None\":{}}" : "Action\":{\"Block\":{}}";
        Created acl = create("WebACL", "\"DefaultAction\":{\"Allow\":{}}," + VISIBILITY
                + ",\"Rules\":[{\"Name\":\"r\",\"Priority\":0,\"" + action + ",\"Statement\":{\"" + type
                + "ReferenceStatement\":{\"ARN\":\"" + referenced.arn() + "\"}}," + VISIBILITY + "}]");

        refused(referenced.delete());
        waf("Get" + type, referenced.key() + "}").statusCode(200)
                .body("LockToken", equalTo(referenced.lockToken()));

        acl.delete().statusCode(200);
        referenced.delete().statusCode(200);
    }

    @ParameterizedTest
    @ValueSource(strings = {"IPSet", "RegexPatternSet"})
    @Order(27)
    void deletingASetARuleGroupReferencesIsRefused(String type) {
        Created set = create(type, members(type));
        Created group = create("RuleGroup", members("RuleGroup") + ",\"Rules\":[{\"Name\":\"r\",\"Priority\":0,"
                + "\"Action\":{\"Block\":{}},\"Statement\":{\"" + type + "ReferenceStatement\":{\"ARN\":\"" + set.arn()
                + "\"}}," + VISIBILITY + "}]");

        refused(set.delete());

        String lockToken = waf("UpdateRuleGroup", group.key() + ",\"LockToken\":\"" + group.lockToken()
                + "\",\"Rules\":[]," + VISIBILITY + "}")
                .statusCode(200).extract().path("NextLockToken");
        set.delete().statusCode(200);
        waf("DeleteRuleGroup", group.key() + ",\"LockToken\":\"" + lockToken + "\"}").statusCode(200);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{\"AndStatement\":{\"Statements\":[{\"NotStatement\":{\"Statement\":%s}},"
                + "{\"GeoMatchStatement\":{\"CountryCodes\":[\"US\"]}}]}}",
        "{\"RateBasedStatement\":{\"Limit\":100,\"AggregateKeyType\":\"IP\",\"ScopeDownStatement\":%s}}",
        "{\"ManagedRuleGroupStatement\":{\"VendorName\":\"AWS\",\"Name\":\"AWSManagedRulesCommonRuleSet\","
                + "\"ScopeDownStatement\":%s}}"
    })
    @Order(28)
    void deletingAnIpSetANestedStatementReferencesIsRefused(String statement) {
        Created set = create("IPSet", IP_SET_MEMBERS);
        Created acl = create("WebACL", "\"DefaultAction\":{\"Allow\":{}}," + VISIBILITY
                + ",\"Rules\":[{\"Name\":\"r\",\"Priority\":0,\"Statement\":"
                + statement.formatted("{\"IPSetReferenceStatement\":{\"ARN\":\"" + set.arn() + "\"}}")
                + "," + VISIBILITY + "}]");

        refused(set.delete());

        acl.delete().statusCode(200);
        set.delete().statusCode(200);
    }

    private static String members(String type) {
        return switch (type) {
            case "IPSet" -> IP_SET_MEMBERS;
            case "RegexPatternSet" -> REGEX_SET_MEMBERS;
            default -> "\"Capacity\":10," + VISIBILITY;
        };
    }

    private static Created create(String type, String members) {
        String name = "in-use-" + UUID.randomUUID();
        ValidatableResponse created = waf("Create" + type,
                "{\"Name\":\"" + name + "\",\"Scope\":\"REGIONAL\"," + members + "}").statusCode(200);
        return new Created(type, name, created.extract().path("Summary.Id"), created.extract().path("Summary.ARN"),
                created.extract().path("Summary.LockToken"));
    }

    private static void refused(ValidatableResponse response) {
        response.statusCode(400)
                .body("__type", equalTo("WAFAssociatedItemException"))
                .body("message", equalTo(IN_USE_MESSAGE));
    }

    private record Created(String type, String name, String id, String arn, String lockToken) {
        /** The opening of a request body that names this resource. */
        String key() {
            return "{\"Name\":\"" + name + "\",\"Scope\":\"REGIONAL\",\"Id\":\"" + id + "\"";
        }

        ValidatableResponse delete() {
            return waf("Delete" + type, key() + ",\"LockToken\":\"" + lockToken + "\"}");
        }
    }
}
