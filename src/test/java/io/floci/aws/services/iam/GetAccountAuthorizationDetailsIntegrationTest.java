package io.floci.aws.services.iam;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.xml.XmlPath;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies GetAccountAuthorizationDetails against the real wire shape (UserDetail, GroupDetail,
 * RoleDetail, ManagedPolicyDetail). IAM state is shared across the whole test suite and the action
 * lists every account's entities, so every assertion locates its own entities by name or ARN, with
 * a Groovy {@code find} or through {@link #detailNames}, rather than asserting on the response as a
 * whole.
 */
@QuarkusTest
class GetAccountAuthorizationDetailsIntegrationTest {

    private static final String IAM_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/iam/aws4_request";

    private static final String TRUST_POLICY =
            "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
            + "\"Principal\":{\"Service\":\"ec2.amazonaws.com\"},\"Action\":\"sts:AssumeRole\"}]}";

    private static final String POLICY_DOCUMENT =
            "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
            + "\"Action\":\"s3:GetObject\",\"Resource\":\"*\"}]}";

    private static RequestSpecification iam(String action) {
        return given().header("Authorization", IAM_AUTH).formParam("Action", action);
    }

    private static String suffix() {
        return Long.toString(System.nanoTime(), 36);
    }

    @Test
    void userDetailIncludesInlinePolicyGroupMembershipAttachedPolicyAndBoundary() {
        String s = suffix();
        String user = "aad-user-" + s;
        String group = "aad-group-" + s;

        iam("CreateUser").formParam("UserName", user)
            .when().post("/").then().statusCode(200);
        iam("PutUserPolicy").formParam("UserName", user)
            .formParam("PolicyName", "inline").formParam("PolicyDocument", POLICY_DOCUMENT)
            .when().post("/").then().statusCode(200);
        iam("CreateGroup").formParam("GroupName", group)
            .when().post("/").then().statusCode(200);
        iam("AddUserToGroup").formParam("GroupName", group).formParam("UserName", user)
            .when().post("/").then().statusCode(200);
        iam("AttachUserPolicy").formParam("UserName", user)
            .formParam("PolicyArn", "arn:aws:iam::aws:policy/ReadOnlyAccess")
            .when().post("/").then().statusCode(200);
        String boundaryArn = iam("CreatePolicy").formParam("PolicyName", "aad-boundary-" + s)
            .formParam("PolicyDocument", POLICY_DOCUMENT)
            .when().post("/").then().statusCode(200)
            .extract().path("CreatePolicyResponse.CreatePolicyResult.Policy.Arn");
        iam("PutUserPermissionsBoundary").formParam("UserName", user).formParam("PermissionsBoundary", boundaryArn)
            .when().post("/").then().statusCode(200);

        iam("GetAccountAuthorizationDetails")
        .when().post("/").then()
            .statusCode(200)
            .contentType("application/xml")
            .body("GetAccountAuthorizationDetailsResponse.GetAccountAuthorizationDetailsResult"
                    + ".UserDetailList.member.find { it.UserName == '" + user + "' }.UserPolicyList.member.PolicyName",
                    equalTo("inline"))
            .body("GetAccountAuthorizationDetailsResponse.GetAccountAuthorizationDetailsResult"
                    + ".UserDetailList.member.find { it.UserName == '" + user + "' }.GroupList.member",
                    equalTo(group))
            .body("GetAccountAuthorizationDetailsResponse.GetAccountAuthorizationDetailsResult"
                    + ".UserDetailList.member.find { it.UserName == '" + user + "' }"
                    + ".AttachedManagedPolicies.member.PolicyArn",
                    equalTo("arn:aws:iam::aws:policy/ReadOnlyAccess"))
            .body("GetAccountAuthorizationDetailsResponse.GetAccountAuthorizationDetailsResult"
                    + ".UserDetailList.member.find { it.UserName == '" + user + "' }"
                    + ".PermissionsBoundary.PermissionsBoundaryArn",
                    equalTo(boundaryArn))
            .body("GetAccountAuthorizationDetailsResponse.GetAccountAuthorizationDetailsResult"
                    + ".UserDetailList.member.find { it.UserName == '" + user + "' }"
                    + ".PermissionsBoundary.PermissionsBoundaryType",
                    equalTo("Policy"));
    }

    @Test
    void groupDetailIncludesInlineAndAttachedPolicies() {
        String s = suffix();
        String group = "aad-group2-" + s;

        iam("CreateGroup").formParam("GroupName", group)
            .when().post("/").then().statusCode(200);
        iam("PutGroupPolicy").formParam("GroupName", group)
            .formParam("PolicyName", "inline").formParam("PolicyDocument", POLICY_DOCUMENT)
            .when().post("/").then().statusCode(200);
        iam("AttachGroupPolicy").formParam("GroupName", group)
            .formParam("PolicyArn", "arn:aws:iam::aws:policy/AmazonS3ReadOnlyAccess")
            .when().post("/").then().statusCode(200);

        iam("GetAccountAuthorizationDetails")
        .when().post("/").then()
            .statusCode(200)
            .body("GetAccountAuthorizationDetailsResponse.GetAccountAuthorizationDetailsResult"
                    + ".GroupDetailList.member.find { it.GroupName == '" + group + "' }"
                    + ".GroupPolicyList.member.PolicyName",
                    equalTo("inline"))
            .body("GetAccountAuthorizationDetailsResponse.GetAccountAuthorizationDetailsResult"
                    + ".GroupDetailList.member.find { it.GroupName == '" + group + "' }"
                    + ".AttachedManagedPolicies.member.PolicyArn",
                    equalTo("arn:aws:iam::aws:policy/AmazonS3ReadOnlyAccess"));
    }

    @Test
    void roleDetailIncludesAssumeRolePolicyInstanceProfileAndAttachedPolicy() {
        String s = suffix();
        String role = "aad-role-" + s;
        String profile = "aad-profile-" + s;

        iam("CreateRole").formParam("RoleName", role).formParam("Path", "/")
            .formParam("AssumeRolePolicyDocument", TRUST_POLICY)
            .when().post("/").then().statusCode(200);
        iam("CreateInstanceProfile").formParam("InstanceProfileName", profile)
            .when().post("/").then().statusCode(200);
        iam("AddRoleToInstanceProfile").formParam("InstanceProfileName", profile).formParam("RoleName", role)
            .when().post("/").then().statusCode(200);
        iam("AttachRolePolicy").formParam("RoleName", role)
            .formParam("PolicyArn", "arn:aws:iam::aws:policy/service-role/AWSLambdaBasicExecutionRole")
            .when().post("/").then().statusCode(200);

        iam("GetAccountAuthorizationDetails")
        .when().post("/").then()
            .statusCode(200)
            .body("GetAccountAuthorizationDetailsResponse.GetAccountAuthorizationDetailsResult"
                    + ".RoleDetailList.member.find { it.RoleName == '" + role + "' }"
                    + ".InstanceProfileList.member.InstanceProfileName",
                    equalTo(profile))
            .body("GetAccountAuthorizationDetailsResponse.GetAccountAuthorizationDetailsResult"
                    + ".RoleDetailList.member.find { it.RoleName == '" + role + "' }"
                    + ".AttachedManagedPolicies.member.PolicyArn",
                    equalTo("arn:aws:iam::aws:policy/service-role/AWSLambdaBasicExecutionRole"))
            // RoleDetail's own AssumeRolePolicyDocument, not just the one embedded via
            // InstanceProfileList's role subset.
            .body("GetAccountAuthorizationDetailsResponse.GetAccountAuthorizationDetailsResult"
                    + ".RoleDetailList.member.find { it.RoleName == '" + role + "' }.AssumeRolePolicyDocument",
                    containsString("ec2.amazonaws.com"));
    }

    @Test
    void localPolicyIncludesVersionListAndAttachmentCountScopedToThisAccount() {
        String s = suffix();
        String policyName = "aad-policy-" + s;
        String user = "aad-policy-user-" + s;

        String arn = iam("CreatePolicy").formParam("PolicyName", policyName)
            .formParam("PolicyDocument", POLICY_DOCUMENT)
            .when().post("/").then().statusCode(200)
            .extract().path("CreatePolicyResponse.CreatePolicyResult.Policy.Arn");
        iam("CreatePolicyVersion").formParam("PolicyArn", arn)
            .formParam("PolicyDocument",
                    "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
                    + "\"Action\":\"s3:PutObject\",\"Resource\":\"*\"}]}")
            .formParam("SetAsDefault", "true")
            .when().post("/").then().statusCode(200);
        iam("CreateUser").formParam("UserName", user)
            .when().post("/").then().statusCode(200);
        iam("AttachUserPolicy").formParam("UserName", user).formParam("PolicyArn", arn)
            .when().post("/").then().statusCode(200);

        iam("GetAccountAuthorizationDetails")
        .when().post("/").then()
            .statusCode(200)
            .body("GetAccountAuthorizationDetailsResponse.GetAccountAuthorizationDetailsResult"
                    + ".Policies.member.find { it.Arn == '" + arn + "' }.AttachmentCount",
                    equalTo("1"))
            .body("GetAccountAuthorizationDetailsResponse.GetAccountAuthorizationDetailsResult"
                    + ".Policies.member.find { it.Arn == '" + arn + "' }.PolicyVersionList.member.VersionId",
                    hasItem("v2"))
            .body("GetAccountAuthorizationDetailsResponse.GetAccountAuthorizationDetailsResult"
                    + ".Policies.member.find { it.Arn == '" + arn + "' }.PolicyVersionList.member.Document",
                    hasItem(containsString("PutObject")));
    }

    @Test
    void filterLeavesOutTheEntityTypesItDoesNotName() {
        String s = suffix();
        String user = "aad-filter-user-" + s;
        String group = "aad-filter-group-" + s;
        String role = "aad-filter-role-" + s;

        iam("CreateUser").formParam("UserName", user).when().post("/").then().statusCode(200);
        iam("CreateGroup").formParam("GroupName", group).when().post("/").then().statusCode(200);
        iam("CreateRole").formParam("RoleName", role).formParam("Path", "/")
            .formParam("AssumeRolePolicyDocument", TRUST_POLICY)
            .when().post("/").then().statusCode(200);

        assertTrue(detailNames(List.of("Role"), "RoleDetailList.member.RoleName").contains(role));
        assertFalse(detailNames(List.of("Role"), "UserDetailList.member.UserName").contains(user));
        assertFalse(detailNames(List.of("Role"), "GroupDetailList.member.GroupName").contains(group));
        assertFalse(detailNames(List.of("User"), "RoleDetailList.member.RoleName").contains(role));
        assertTrue(detailNames(List.of("User"), "UserDetailList.member.UserName").contains(user));
    }

    @Test
    void severalFilterEntriesAnswerWithEachNamedType() {
        String s = suffix();
        String user = "aad-multi-user-" + s;
        String group = "aad-multi-group-" + s;
        String role = "aad-multi-role-" + s;
        String policy = "aad-multi-policy-" + s;

        iam("CreateUser").formParam("UserName", user).when().post("/").then().statusCode(200);
        iam("CreateGroup").formParam("GroupName", group).when().post("/").then().statusCode(200);
        iam("CreateRole").formParam("RoleName", role).formParam("Path", "/")
            .formParam("AssumeRolePolicyDocument", TRUST_POLICY)
            .when().post("/").then().statusCode(200);
        iam("CreatePolicy").formParam("PolicyName", policy).formParam("PolicyDocument", POLICY_DOCUMENT)
            .when().post("/").then().statusCode(200);

        List<String> both = List.of("User", "Group");
        assertTrue(detailNames(both, "UserDetailList.member.UserName").contains(user));
        assertTrue(detailNames(both, "GroupDetailList.member.GroupName").contains(group));
        assertFalse(detailNames(both, "RoleDetailList.member.RoleName").contains(role));
        assertFalse(detailNames(both, "Policies.member.PolicyName").contains(policy));
    }

    @Test
    void theTwoPolicyFiltersSplitTheManagedPolicyListByKind() {
        String s = suffix();
        String local = "aad-kind-policy-" + s;
        String user = "aad-kind-user-" + s;
        String attached = "arn:aws:iam::aws:policy/AmazonS3ReadOnlyAccess";

        String arn = iam("CreatePolicy").formParam("PolicyName", local)
            .formParam("PolicyDocument", POLICY_DOCUMENT)
            .when().post("/").then().statusCode(200)
            .extract().path("CreatePolicyResponse.CreatePolicyResult.Policy.Arn");
        iam("CreateUser").formParam("UserName", user).when().post("/").then().statusCode(200);
        iam("AttachUserPolicy").formParam("UserName", user).formParam("PolicyArn", attached)
            .when().post("/").then().statusCode(200);

        List<String> localArns = detailNames(List.of("LocalManagedPolicy"), "Policies.member.Arn");
        assertTrue(localArns.contains(arn));
        assertFalse(localArns.contains(attached));

        List<String> managedArns = detailNames(List.of("AWSManagedPolicy"), "Policies.member.Arn");
        assertTrue(managedArns.contains(attached));
        assertFalse(managedArns.contains(arn));

        assertFalse(detailNames(List.of("User"), "Policies.member.Arn").contains(arn));
        assertFalse(detailNames(List.of("LocalManagedPolicy"), "UserDetailList.member.UserName").contains(user));
    }

    @Test
    void anUnfilteredCallStillListsEveryTypeAsOnePage() {
        String s = suffix();
        String user = "aad-all-user-" + s;
        String role = "aad-all-role-" + s;
        String policy = "aad-all-policy-" + s;

        iam("CreateUser").formParam("UserName", user).when().post("/").then().statusCode(200);
        iam("CreateRole").formParam("RoleName", role).formParam("Path", "/")
            .formParam("AssumeRolePolicyDocument", TRUST_POLICY)
            .when().post("/").then().statusCode(200);
        iam("CreatePolicy").formParam("PolicyName", policy).formParam("PolicyDocument", POLICY_DOCUMENT)
            .when().post("/").then().statusCode(200);

        assertTrue(detailNames(List.of(), "UserDetailList.member.UserName").contains(user));
        assertTrue(detailNames(List.of(), "RoleDetailList.member.RoleName").contains(role));
        assertTrue(detailNames(List.of(), "Policies.member.PolicyName").contains(policy));
        assertFalse(detailNames(List.of(), "Policies.member.Arn").isEmpty());
    }

    /**
     * One page of a call that names {@code Role} and asks for {@code maxItems} entities: the role
     * names it carries, the names the three lists it dropped carry, and the continuation it issued.
     */
    private record RolePage(List<String> roles, List<String> dropped, boolean truncated, String marker) {}

    private static RolePage rolePage(String maxItems, String marker) {
        RequestSpecification request = iam("GetAccountAuthorizationDetails")
                .formParam("Filter.member.1", "Role").formParam("MaxItems", maxItems);
        if (marker != null) {
            request = request.formParam("Marker", marker);
        }
        XmlPath xml = request.when().post("/").then().statusCode(200).extract().xmlPath();
        String result = "GetAccountAuthorizationDetailsResponse.GetAccountAuthorizationDetailsResult.";
        List<String> dropped = new ArrayList<>(members(xml, result + "UserDetailList.member.UserName"));
        dropped.addAll(members(xml, result + "GroupDetailList.member.GroupName"));
        dropped.addAll(members(xml, result + "Policies.member.Arn"));
        String issued = xml.getString(result + "Marker");
        return new RolePage(members(xml, result + "RoleDetailList.member.RoleName"), dropped,
                Boolean.parseBoolean(xml.getString(result + "IsTruncated")),
                issued == null || issued.isEmpty() ? null : issued);
    }

    /** The members one list of the response holds, which reads as empty when the list carries none. */
    private static List<String> members(XmlPath xml, String path) {
        List<String> found = xml.getList(path, String.class);
        return found == null ? List.of() : found;
    }

    @Test
    void maxItemsPagesTheRolesTheFilterNamesAndNothingItDropped() {
        String s = suffix();
        String user = "aad-page-user-" + s;
        String roleA = "aad-page-role-a-" + s;
        String roleB = "aad-page-role-b-" + s;

        // The user is created first and users are listed before roles, so a limit drawn from the
        // unfiltered sequence is spent on it and the first role page answers with no role at all.
        iam("CreateUser").formParam("UserName", user).when().post("/").then().statusCode(200);
        for (String role : List.of(roleA, roleB)) {
            iam("CreateRole").formParam("RoleName", role).formParam("Path", "/")
                .formParam("AssumeRolePolicyDocument", TRUST_POLICY)
                .when().post("/").then().statusCode(200);
        }

        List<String> walked = new ArrayList<>();
        RolePage page = rolePage("1", null);
        for (int index = 0; index < 5; index++) {
            assertEquals(List.of(), page.dropped(), "page " + index + " lists an entity the filter dropped");
            assertEquals(1, page.roles().size(), "page " + index + " spends its MaxItems budget on roles");
            walked.addAll(page.roles());
            if (!page.truncated()) {
                assertNull(page.marker(), "the last page carries no Marker");
                break;
            }
            assertNotNull(page.marker(), "a truncated page carries a Marker");
            page = rolePage("1", page.marker());
        }
        assertEquals(walked.size(), new HashSet<>(walked).size(), "one role is listed on two pages");

        RolePage every = rolePage("1000", null);
        assertTrue(every.roles().containsAll(List.of(roleA, roleB)), "the role filter lists both roles at once");
        assertEquals(List.of(), every.dropped(), "the unpaginated role filter lists no other type");
    }

    /**
     * The names one list of the response carries, as the request's {@code Filter} entries leave it:
     * a type the filter drops comes back with no members, which reads here as an empty list rather
     * than a missing one, since the element is written either way.
     */
    private static List<String> detailNames(List<String> filters, String path) {
        RequestSpecification request = iam("GetAccountAuthorizationDetails");
        for (int index = 0; index < filters.size(); index++) {
            request = request.formParam("Filter.member." + (index + 1), filters.get(index));
        }
        List<String> names = request.when().post("/").then().statusCode(200)
                .extract().xmlPath()
                .getList("GetAccountAuthorizationDetailsResponse.GetAccountAuthorizationDetailsResult." + path,
                        String.class);
        return names == null ? List.of() : names;
    }
}
