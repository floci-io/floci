package io.floci.aws.services.iam;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.xml.XmlPath;
import io.restassured.response.Response;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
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
    private static final String THIRD_ACCOUNT = "730000000533";
    private static final String MANAGED_POLICY_ARN = "arn:aws:iam::aws:policy/AmazonS3ReadOnlyAccess";
    /** Two catalog policies whose name order and ARN order disagree, so the paging key is pinned. */
    private static final String LISTED_FIRST = "arn:aws:iam::aws:policy/service-role/AIDevOpsChannelAccessPolicy";
    private static final String LISTED_SECOND = "arn:aws:iam::aws:policy/AIDevOpsOperatorAppAccessPolicy";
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
            if (arn != null) {
                cleanup(FIRST_ACCOUNT, "DetachRolePolicy", Map.of("RoleName", roleName, "PolicyArn", arn));
                cleanup(FIRST_ACCOUNT, "DeletePolicy", Map.of("PolicyArn", arn));
            }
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
     * Every page an {@code OnlyAttached} listing answers holds exactly one attached policy, and no
     * policy arrives twice. Pages of one are what separates a filter applied before paging from one
     * applied after: a listing that paged the whole catalog first would either hand back an unattached
     * policy or repeat and skip ARNs across its markers.
     */
    @Test
    void onlyAttachedKeepsUnattachedPoliciesOffEveryPage() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String roleName = "paged-only-attached-" + suffix;
        String attachedName = "paged-attached-" + suffix;
        String unattachedName = "paged-unattached-" + suffix;
        String attachedArn = null;
        String unattachedArn = null;
        try {
            iam(FIRST_ACCOUNT, "CreateRole", Map.of("RoleName", roleName, "AssumeRolePolicyDocument", TRUST_POLICY))
                    .then().statusCode(200);
            attachedArn = iam(FIRST_ACCOUNT, "CreatePolicy",
                    Map.of("PolicyName", attachedName, "PolicyDocument", POLICY_DOCUMENT))
                    .then().statusCode(200).extract().xmlPath()
                    .getString("CreatePolicyResponse.CreatePolicyResult.Policy.Arn");
            unattachedArn = iam(FIRST_ACCOUNT, "CreatePolicy",
                    Map.of("PolicyName", unattachedName, "PolicyDocument", POLICY_DOCUMENT))
                    .then().statusCode(200).extract().xmlPath()
                    .getString("CreatePolicyResponse.CreatePolicyResult.Policy.Arn");
            iam(FIRST_ACCOUNT, "AttachRolePolicy", Map.of("RoleName", roleName, "PolicyArn", attachedArn))
                    .then().statusCode(200);
            iam(FIRST_ACCOUNT, "AttachRolePolicy", Map.of("RoleName", roleName, "PolicyArn", MANAGED_POLICY_ARN))
                    .then().statusCode(200);

            Map<String, String> params = new LinkedHashMap<>();
            params.put("Scope", "All");
            params.put("OnlyAttached", "true");
            params.put("MaxItems", "1");
            Set<String> seen = new LinkedHashSet<>();
            int pages = 0;
            boolean truncated = true;
            while (truncated) {
                XmlPath page = iam(FIRST_ACCOUNT, "ListPolicies", params).then().statusCode(200).extract().xmlPath();
                List<String> arns = members(page, "Arn");
                List<String> counts = members(page, "AttachmentCount");
                assertEquals(1, arns.size(), "a page of MaxItems=1 must hold one policy");
                assertEquals(arns.size(), counts.size(), "the page's counts must line up with its policies");
                for (int i = 0; i < arns.size(); i++) {
                    String arn = arns.get(i);
                    String count = counts.get(i);
                    assertFalse("0".equals(count), () -> "an unattached policy reached the filtered page: " + arn);
                    assertTrue(seen.add(arn), () -> "a policy arrived on two pages: " + arn);
                }
                truncated = "true".equals(page.getString(RESULT + "IsTruncated"));
                String marker = page.getString(RESULT + "Marker");
                assertTrue(!truncated || marker != null && !marker.isEmpty(),
                        "a truncated page must hand back the marker the next one is read from");
                if (truncated) {
                    params.put("Marker", marker);
                }
                pages++;
            }
            assertEquals(pages, seen.size(), "one policy per page means one new ARN per page");
            assertTrue(pages > 1, "two attached policies at MaxItems=1 must answer more than one page");
            assertTrue(seen.containsAll(List.of(attachedArn, MANAGED_POLICY_ARN)),
                    "both attached policies must reach the filtered listing: " + seen);
            assertFalse(seen.contains(unattachedArn), "the unattached policy must stay off the filtered listing");
        } finally {
            if (attachedArn != null) {
                cleanup(FIRST_ACCOUNT, "DetachRolePolicy", Map.of("RoleName", roleName, "PolicyArn", attachedArn));
                cleanup(FIRST_ACCOUNT, "DeletePolicy", Map.of("PolicyArn", attachedArn));
            }
            if (unattachedArn != null) {
                cleanup(FIRST_ACCOUNT, "DeletePolicy", Map.of("PolicyArn", unattachedArn));
            }
            cleanup(FIRST_ACCOUNT, "DetachRolePolicy", Map.of("RoleName", roleName, "PolicyArn", MANAGED_POLICY_ARN));
            cleanup(FIRST_ACCOUNT, "DeleteRole", Map.of("RoleName", roleName));
        }
    }

    /**
     * A marker whose policy leaves the listing before the next page is read still resumes at the
     * catalog policy after it. The pair below is listed by name and would be keyed by path:
     * {@code AIDevOpsChannelAccessPolicy} answers first and sits under {@code /service-role/}, so a
     * key built from its ARN ranks it behind the flat {@code AIDevOpsOperatorAppAccessPolicy} and the
     * resumed page finds nothing greater than the marker.
     */
    @Test
    void aMarkerWhosePolicyWasDetachedResumesAtTheNextCatalogPolicy() {
        String roleName = "detached-marker-" + Long.toString(System.nanoTime(), 36);
        iam(THIRD_ACCOUNT, "CreateRole", Map.of("RoleName", roleName, "AssumeRolePolicyDocument", TRUST_POLICY))
                .then().statusCode(200);
        try {
            iam(THIRD_ACCOUNT, "AttachRolePolicy", Map.of("RoleName", roleName, "PolicyArn", LISTED_FIRST))
                    .then().statusCode(200);
            iam(THIRD_ACCOUNT, "AttachRolePolicy", Map.of("RoleName", roleName, "PolicyArn", LISTED_SECOND))
                    .then().statusCode(200);
            Map<String, String> params = new LinkedHashMap<>();
            params.put("Scope", "AWS");
            params.put("OnlyAttached", "true");
            params.put("MaxItems", "1");
            XmlPath first = iam(THIRD_ACCOUNT, "ListPolicies", params).then().statusCode(200).extract().xmlPath();
            assertEquals(List.of(LISTED_FIRST), members(first, "Arn"));
            assertEquals("true", first.getString(RESULT + "IsTruncated"));
            String marker = first.getString(RESULT + "Marker");

            iam(THIRD_ACCOUNT, "DetachRolePolicy", Map.of("RoleName", roleName, "PolicyArn", LISTED_FIRST))
                    .then().statusCode(200);

            params.put("Marker", marker);
            XmlPath second = iam(THIRD_ACCOUNT, "ListPolicies", params).then().statusCode(200).extract().xmlPath();
            assertEquals(List.of(LISTED_SECOND), members(second, "Arn"),
                    "a marker whose policy was detached must still hand back the catalog policy after it");
        } finally {
            cleanup(THIRD_ACCOUNT, "DetachRolePolicy", Map.of("RoleName", roleName, "PolicyArn", LISTED_FIRST));
            cleanup(THIRD_ACCOUNT, "DetachRolePolicy", Map.of("RoleName", roleName, "PolicyArn", LISTED_SECOND));
            cleanup(THIRD_ACCOUNT, "DeleteRole", Map.of("RoleName", roleName));
        }
    }

    /**
     * The member is read strictly, the way this handler reads its other booleans: a value that is
     * neither {@code true} nor {@code false} is a caller's mistake, not a request for the unfiltered
     * listing, and it must not be coerced into one.
     */
    @Test
    void onlyAttachedOutsideTrueAndFalseIsRefused() {
        iam(FIRST_ACCOUNT, "ListPolicies", request("Local", "yes")).then().statusCode(400)
                .body("ErrorResponse.Error.Code", equalTo("ValidationError"))
                .body("ErrorResponse.Error.Message", equalTo("Invalid value for OnlyAttached: yes"));
        for (String value : List.of("true", "false", "TRUE", "False")) {
            iam(FIRST_ACCOUNT, "ListPolicies", request("Local", value)).then().statusCode(200);
        }
    }

    /** One page's {@code Policies.member} values, which a page of one renders as a node, not a list. */
    private static List<String> members(XmlPath page, String leaf) {
        Object node = page.get(RESULT + "Policies.member." + leaf);
        if (node == null) {
            return List.of();
        }
        if (node instanceof List<?> values) {
            return values.stream().map(String::valueOf).toList();
        }
        return List.of(String.valueOf(node));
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
