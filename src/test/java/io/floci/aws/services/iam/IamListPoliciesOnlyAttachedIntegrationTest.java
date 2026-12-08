package io.floci.aws.services.iam;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.xml.XmlPath;
import io.restassured.response.Response;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code OnlyAttached} on ListPolicies. The request model declares it, and the listing ignored it,
 * so a caller that asked for attached policies alone still read back every unattached one.
 *
 * <p>The filter splits by policy kind: a customer managed policy carries its own count in this
 * account's store, while an AWS managed policy's counter is process-wide, so its attached state is
 * decided from the calling account's principals instead.
 */
@QuarkusTest
class IamListPoliciesOnlyAttachedIntegrationTest {

    private static final String FIRST_ACCOUNT = "730000000531";
    private static final String SECOND_ACCOUNT = "730000000532";
    private static final String MANAGED_POLICY_ARN = "arn:aws:iam::aws:policy/AmazonS3ReadOnlyAccess";
    private static final String POLICY_DOCUMENT =
            "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"s3:List*\",\"Resource\":\"*\"}]}";
    private static final String TRUST_POLICY = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
            "Principal":{"Service":"ec2.amazonaws.com"},"Action":"sts:AssumeRole"}]}
            """;
    private static final String RESULT = "ListPoliciesResponse.ListPoliciesResult.";

    @Test
    void onlyAttachedHidesACustomerPolicyUntilSomethingCarriesIt() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String policyName = "only-attached-" + suffix;
        String roleName = "only-attached-role-" + suffix;
        String arn = null;
        try {
            iam(FIRST_ACCOUNT, "CreateRole", Map.of("RoleName", roleName, "AssumeRolePolicyDocument", TRUST_POLICY))
                    .then().statusCode(200);
            arn = iam(FIRST_ACCOUNT, "CreatePolicy",
                    Map.of("PolicyName", policyName, "PolicyDocument", POLICY_DOCUMENT))
                    .then().statusCode(200)
                    .extract().xmlPath()
                    .getString("CreatePolicyResponse.CreatePolicyResult.Policy.Arn");

            assertTrue(lists(FIRST_ACCOUNT, "Local", null, arn), "an unattached policy is listed when the member is absent");
            assertTrue(lists(FIRST_ACCOUNT, "Local", "false", arn), "an unattached policy is listed when OnlyAttached is false");
            assertFalse(lists(FIRST_ACCOUNT, "Local", "true", arn), "OnlyAttached=true must not list an unattached policy");

            iam(FIRST_ACCOUNT, "AttachRolePolicy", Map.of("RoleName", roleName, "PolicyArn", arn))
                    .then().statusCode(200);
            assertTrue(lists(FIRST_ACCOUNT, "Local", "true", arn), "the attached policy must come back on the next call");
            assertTrue(lists(FIRST_ACCOUNT, "Local", null, arn), "the unfiltered listing keeps answering it");

            iam(FIRST_ACCOUNT, "DetachRolePolicy", Map.of("RoleName", roleName, "PolicyArn", arn))
                    .then().statusCode(200);
            assertFalse(lists(FIRST_ACCOUNT, "Local", "true", arn), "detaching must take the policy out of the filtered listing");
        } finally {
            cleanup(FIRST_ACCOUNT, "DetachRolePolicy", Map.of("RoleName", roleName, "PolicyArn", arn));
            cleanup(FIRST_ACCOUNT, "DeletePolicy", Map.of("PolicyArn", arn == null ? "none" : arn));
            cleanup(FIRST_ACCOUNT, "DeleteRole", Map.of("RoleName", roleName));
        }
    }

    @Test
    void onlyAttachedFiltersTheAwsManagedCatalogPerAccount() {
        String roleName = "managed-only-attached-" + Long.toString(System.nanoTime(), 36);
        for (String account : List.of(FIRST_ACCOUNT, SECOND_ACCOUNT)) {
            iam(account, "CreateRole", Map.of("RoleName", roleName, "AssumeRolePolicyDocument", TRUST_POLICY))
                    .then().statusCode(200);
        }
        try {
            iam(FIRST_ACCOUNT, "AttachRolePolicy", Map.of("RoleName", roleName, "PolicyArn", MANAGED_POLICY_ARN))
                    .then().statusCode(200);

            assertTrue(lists(FIRST_ACCOUNT, "AWS", "true", MANAGED_POLICY_ARN),
                    "the account that attached it must see it under OnlyAttached=true");
            assertFalse(lists(SECOND_ACCOUNT, "AWS", "true", MANAGED_POLICY_ARN),
                    "another account's attachment must not make the catalog policy attached here");
            assertTrue(lists(SECOND_ACCOUNT, "AWS", null, MANAGED_POLICY_ARN),
                    "the unfiltered listing still answers the whole catalog");

            iam(FIRST_ACCOUNT, "DetachRolePolicy", Map.of("RoleName", roleName, "PolicyArn", MANAGED_POLICY_ARN))
                    .then().statusCode(200);
            assertFalse(lists(FIRST_ACCOUNT, "AWS", "true", MANAGED_POLICY_ARN),
                    "detaching must take it out of the filtered listing again");
        } finally {
            for (String account : List.of(FIRST_ACCOUNT, SECOND_ACCOUNT)) {
                cleanup(account, "DetachRolePolicy", Map.of("RoleName", roleName, "PolicyArn", MANAGED_POLICY_ARN));
                cleanup(account, "DeleteRole", Map.of("RoleName", roleName));
            }
        }
    }

    /**
     * Every page an {@code OnlyAttached} listing answers holds attached policies only, which is the
     * property a filter placed after paging, or one reading a policy's own process-wide counter,
     * would break.
     */
    @Test
    void onlyAttachedKeepsUnattachedPoliciesOffEveryPage() {
        String roleName = "paged-only-attached-" + Long.toString(System.nanoTime(), 36);
        iam(FIRST_ACCOUNT, "CreateRole", Map.of("RoleName", roleName, "AssumeRolePolicyDocument", TRUST_POLICY))
                .then().statusCode(200);
        try {
            iam(FIRST_ACCOUNT, "AttachRolePolicy", Map.of("RoleName", roleName, "PolicyArn", MANAGED_POLICY_ARN))
                    .then().statusCode(200);
            Map<String, String> params = request("AWS", "true");
            int listed = 0;
            while (true) {
                XmlPath page = iam(FIRST_ACCOUNT, "ListPolicies", params).then().statusCode(200).extract().xmlPath();
                List<String> counts = page.getList(RESULT + "Policies.member.AttachmentCount", String.class);
                List<String> names = page.getList(RESULT + "Policies.member.PolicyName", String.class);
                assertEquals(counts == null ? 0 : counts.size(), names == null ? 0 : names.size());
                if (counts != null) {
                    listed += counts.size();
                    for (String count : counts) {
                        assertFalse("0".equals(count),
                                () -> "an unattached policy reached the filtered page: " + names);
                    }
                }
                String marker = page.getString(RESULT + "Marker");
                if (!"true".equals(page.getString(RESULT + "IsTruncated")) || marker == null || marker.isEmpty()) {
                    break;
                }
                params.put("Marker", marker);
            }
            assertTrue(listed > 0, MANAGED_POLICY_ARN + " should have carried at least one page");
        } finally {
            cleanup(FIRST_ACCOUNT, "DetachRolePolicy", Map.of("RoleName", roleName, "PolicyArn", MANAGED_POLICY_ARN));
            cleanup(FIRST_ACCOUNT, "DeleteRole", Map.of("RoleName", roleName));
        }
    }

    private boolean lists(String account, String scope, String onlyAttached, String arn) {
        Map<String, String> params = request(scope, onlyAttached);
        while (true) {
            XmlPath page = iam(account, "ListPolicies", params).then().statusCode(200).extract().xmlPath();
            String found = page.getString(RESULT + "Policies.member.find { it.Arn == '" + arn + "' }.Arn");
            if (found != null && !found.isEmpty()) {
                return true;
            }
            String marker = page.getString(RESULT + "Marker");
            if (!"true".equals(page.getString(RESULT + "IsTruncated")) || marker == null || marker.isEmpty()) {
                return false;
            }
            params.put("Marker", marker);
        }
    }

    private static Map<String, String> request(String scope, String onlyAttached) {
        Map<String, String> params = new LinkedHashMap<>();
        params.put("Scope", scope);
        params.put("MaxItems", "1000");
        if (onlyAttached != null) {
            params.put("OnlyAttached", onlyAttached);
        }
        return params;
    }

    private void cleanup(String account, String action, Map<String, String> params) {
        Response response = iam(account, action, params);
        if (response.statusCode() != 200) {
            // The entity may never have been created, which leaves nothing to remove.
            assertEquals(404, response.statusCode(), action + " answered " + response.statusCode());
        }
    }

    private Response iam(String account, String action, Map<String, String> params) {
        return given()
                .contentType("application/x-www-form-urlencoded")
                .header("Authorization", "AWS4-HMAC-SHA256 Credential=" + account
                        + "/20260923/us-east-1/iam/aws4_request")
                .formParam("Action", action)
                .formParam("Version", "2010-05-08")
                .formParams(params)
                .when().post("/");
    }
}
