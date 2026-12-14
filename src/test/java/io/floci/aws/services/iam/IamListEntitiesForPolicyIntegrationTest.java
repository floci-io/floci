package io.floci.aws.services.iam;

import io.floci.aws.core.common.XmlParser;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies the IAM ListEntitiesForPolicy query action returns the roles, users and groups a managed
 * policy is attached to under PolicyRoles/PolicyUsers/PolicyGroups, and an empty result for a policy
 * with no attachments. An EntityFilter narrows the response to the one kind it names. IAM is the
 * Query API (form-encoded request, XML response); Docker-free.
 */
@QuarkusTest
class IamListEntitiesForPolicyIntegrationTest {

    private static final String IAM_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/iam/aws4_request";

    private static final String EC2_TRUST_POLICY =
            "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
            + "\"Principal\":{\"Service\":\"ec2.amazonaws.com\"},\"Action\":\"sts:AssumeRole\"}]}";

    private String iam(String action, String... kv) {
        RequestSpecification req = given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", IAM_AUTH)
            .formParam("Action", action);
        for (int i = 0; i + 1 < kv.length; i += 2) {
            req = req.formParam(kv[i], kv[i + 1]);
        }
        return req.when().post("/").then().statusCode(200).extract().asString();
    }

    private String listEntities(String policyArn) {
        return listEntities(policyArn, null);
    }

    /** An absent {@code entityFilter} leaves out the form parameter, so the request asks for all kinds. */
    private String listEntities(String policyArn, String entityFilter) {
        return listEntitiesResponse(policyArn, entityFilter).statusCode(200).extract().asString();
    }

    /**
     * The {@code ListEntitiesForPolicy} response before its status is asserted, so the 200, 400 and 404
     * cases all build the request here. An absent {@code entityFilter} leaves out the form parameter.
     */
    private ValidatableResponse listEntitiesResponse(String policyArn, String entityFilter) {
        RequestSpecification req = given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", IAM_AUTH)
            .formParam("Action", "ListEntitiesForPolicy")
            .formParam("PolicyArn", policyArn);
        if (entityFilter != null) {
            req = req.formParam("EntityFilter", entityFilter);
        }
        return req.when().post("/").then();
    }

    /** Creates a managed policy with one {@code s3:GetObject} statement and the three entities to attach it to. */
    private String createPolicyAndEntities(String policyName, String roleName, String userName,
                                           String groupName) {
        String createPolicy = iam("CreatePolicy",
                "PolicyName", policyName,
                "PolicyDocument",
                "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"s3:GetObject\",\"Resource\":\"*\"}]}");
        String policyArn = XmlParser.extractFirst(createPolicy, "Arn", null);
        assertNotNull(policyArn, "CreatePolicy should return an ARN");
        iam("CreateRole", "RoleName", roleName, "AssumeRolePolicyDocument", EC2_TRUST_POLICY);
        iam("CreateUser", "UserName", userName);
        iam("CreateGroup", "GroupName", groupName);
        return policyArn;
    }

    /** Attaches a managed policy to the role, user and group with these names. */
    private void attachPolicyToAll(String policyArn, String roleName, String userName, String groupName) {
        iam("AttachRolePolicy", "RoleName", roleName, "PolicyArn", policyArn);
        iam("AttachUserPolicy", "UserName", userName, "PolicyArn", policyArn);
        iam("AttachGroupPolicy", "GroupName", groupName, "PolicyArn", policyArn);
    }

    /**
     * Creates a policy attached to one role, one user and one group whose names are given, and
     * returns the policy ARN.
     */
    private String policyAttachedTo(String roleName, String userName, String groupName) {
        String policyArn = createPolicyAndEntities(roleName + "-policy", roleName, userName, groupName);
        attachPolicyToAll(policyArn, roleName, userName, groupName);
        return policyArn;
    }

    @Test
    void listsRolesUsersAndGroupsAPolicyIsAttachedTo() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String policyName = "lefp-policy-" + suffix;
        String roleName = "lefp-role-" + suffix;
        String userName = "lefp-user-" + suffix;
        String groupName = "lefp-group-" + suffix;

        String policyArn = createPolicyAndEntities(policyName, roleName, userName, groupName);

        // A policy with no attachments yet: all three entity lists are empty.
        listEntitiesResponse(policyArn, null).statusCode(200)
            .body(allOf(not(containsString(roleName)), not(containsString(userName)), not(containsString(groupName))));

        attachPolicyToAll(policyArn, roleName, userName, groupName);

        // Now the response exposes all three entity groups with SDK-readable names and ids.
        String entities = listEntities(policyArn);
        assertEquals(List.of("PolicyGroups", "PolicyUsers", "PolicyRoles", "IsTruncated"),
                XmlParser.childElementNames(entities, "ListEntitiesForPolicyResult"));
        List<Map<String, String>> members = XmlParser.extractGroups(entities, "member");
        assertMember(members, "RoleName", roleName, "RoleId");
        assertMember(members, "UserName", userName, "UserId");
        assertMember(members, "GroupName", groupName, "GroupId");
    }

    @Test
    void entityFilterKeepsOnlyTheNamedEntityKind() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String roleName = "lefp-filter-role-" + suffix;
        String userName = "lefp-filter-user-" + suffix;
        String groupName = "lefp-filter-group-" + suffix;
        String policyArn = policyAttachedTo(roleName, userName, groupName);

        assertEquals(List.of("RoleName"), memberKeys(policyArn, "Role", roleName, userName, groupName));
        assertEquals(List.of("UserName"), memberKeys(policyArn, "User", roleName, userName, groupName));
        assertEquals(List.of("GroupName"), memberKeys(policyArn, "Group", roleName, userName, groupName));

        // The filtered response still reports the three lists, so a reader sees the empty ones.
        assertEquals(List.of("PolicyGroups", "PolicyUsers", "PolicyRoles", "IsTruncated"),
                XmlParser.childElementNames(listEntities(policyArn, "Role"), "ListEntitiesForPolicyResult"));
    }

    @Test
    void absentEntityFilterKeepsEveryAttachedKind() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String roleName = "lefp-all-role-" + suffix;
        String userName = "lefp-all-user-" + suffix;
        String groupName = "lefp-all-group-" + suffix;
        String policyArn = policyAttachedTo(roleName, userName, groupName);

        assertEquals(List.of("GroupName", "RoleName", "UserName"),
                memberKeys(policyArn, null, roleName, userName, groupName));
    }

    @Test
    void entityFilterNamingAPolicyKindMatchesNoEntity() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String roleName = "lefp-kind-role-" + suffix;
        String userName = "lefp-kind-user-" + suffix;
        String groupName = "lefp-kind-group-" + suffix;
        String policyArn = policyAttachedTo(roleName, userName, groupName);

        assertEquals(List.of(), memberKeys(policyArn, "AWSManagedPolicy", roleName, userName, groupName));
    }

    @Test
    void entityFilterOutsideTheEnumIsRefusedBeforeTheStoreIsRead() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String policyArn = policyAttachedTo("lefp-enum-role-" + suffix, "lefp-enum-user-" + suffix,
                "lefp-enum-group-" + suffix);

        // Both an out-of-enum value and an empty one fail the model-driven enum constraint, so
        // neither a misspelling nor a blank reaches the handler.
        for (String entityFilter : List.of("NotAnEntityKind", "")) {
            listEntitiesResponse(policyArn, entityFilter).statusCode(400)
                .body(containsString("must satisfy enum value set"));
        }
    }

    /** The name element of each member an EntityFilter returns, so a filtered page is compared by kind. */
    private List<String> memberKeys(String policyArn, String entityFilter, String roleName,
                                    String userName, String groupName) {
        String body = listEntities(policyArn, entityFilter);
        return XmlParser.extractGroups(body, "member").stream().map(member -> {
            if (roleName.equals(member.get("RoleName"))) {
                return "RoleName";
            }
            if (userName.equals(member.get("UserName"))) {
                return "UserName";
            }
            if (groupName.equals(member.get("GroupName"))) {
                return "GroupName";
            }
            throw new AssertionError("unexpected member " + member);
        }).sorted().toList();
    }

    @Test
    void policyUsageFilterSeparatesAttachmentsFromPermissionsBoundaries() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String roleName = "lefp-usage-role-" + suffix;
        String userName = "lefp-usage-user-" + suffix;
        String groupName = "lefp-usage-group-" + suffix;
        String boundedRole = "lefp-usage-bounded-role-" + suffix;
        String boundedUser = "lefp-usage-bounded-user-" + suffix;
        String policyArn = policyAttachedTo(roleName, userName, groupName);
        iam("CreateRole", "RoleName", boundedRole, "PermissionsBoundary", policyArn, "AssumeRolePolicyDocument", EC2_TRUST_POLICY);
        iam("CreateUser", "UserName", boundedUser, "PermissionsBoundary", policyArn);
        String bothUser = "lefp-usage-both-user-" + suffix;
        iam("CreateUser", "UserName", bothUser, "PermissionsBoundary", policyArn);
        iam("AttachUserPolicy", "UserName", bothUser, "PolicyArn", policyArn);

        assertEquals(List.of(bothUser, boundedRole, boundedUser),
                memberNames(iam("ListEntitiesForPolicy", "PolicyArn", policyArn,
                        "PolicyUsageFilter", "PermissionsBoundary")));
        assertEquals(List.of(bothUser, groupName, roleName, userName),
                memberNames(iam("ListEntitiesForPolicy", "PolicyArn", policyArn,
                        "PolicyUsageFilter", "PermissionsPolicy")));
        // Without a usage filter both uses are listed, and an entity that has both appears once.
        assertEquals(List.of(bothUser, boundedRole, boundedUser, groupName, roleName, userName),
                memberNames(iam("ListEntitiesForPolicy", "PolicyArn", policyArn)));
        assertEquals(List.of(bothUser, boundedUser),
                memberNames(iam("ListEntitiesForPolicy", "PolicyArn", policyArn,
                        "PolicyUsageFilter", "PermissionsBoundary", "EntityFilter", "User")));
    }

    @Test
    void pathPrefixKeepsOnlyEntitiesUnderThePath() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String path = "/lefp-path-" + suffix + "/";
        String policyArn = policyAttachedTo("lefp-path-role-" + suffix, "lefp-path-user-" + suffix,
                "lefp-path-group-" + suffix);
        String pathedRole = "lefp-pathed-role-" + suffix;
        String pathedUser = "lefp-pathed-user-" + suffix;
        String pathedGroup = "lefp-pathed-group-" + suffix;
        iam("CreateRole", "RoleName", pathedRole, "Path", path, "AssumeRolePolicyDocument", EC2_TRUST_POLICY);
        iam("CreateUser", "UserName", pathedUser, "Path", path);
        iam("CreateGroup", "GroupName", pathedGroup, "Path", path);
        attachPolicyToAll(policyArn, pathedRole, pathedUser, pathedGroup);

        assertEquals(List.of(pathedGroup, pathedRole, pathedUser),
                memberNames(iam("ListEntitiesForPolicy", "PolicyArn", policyArn, "PathPrefix", path)));
        assertEquals(6, memberNames(iam("ListEntitiesForPolicy", "PolicyArn", policyArn, "PathPrefix", "/")).size());
    }

    /** The role, user and group names a ListEntitiesForPolicy response lists, sorted. */
    private static List<String> memberNames(String body) {
        return XmlParser.extractGroups(body, "member").stream()
                .map(member -> member.getOrDefault("RoleName",
                        member.getOrDefault("UserName", member.get("GroupName"))))
                .sorted()
                .toList();
    }

    @Test
    void unknownPolicyArnReturnsNoSuchEntity() {
        listEntitiesResponse("arn:aws:iam::000000000000:policy/does-not-exist-"
                + Long.toString(System.nanoTime(), 36), null).statusCode(404)
            .body(containsString("NoSuchEntity"));
    }

    private static void assertMember(List<Map<String, String>> members, String nameElement,
                                     String expectedName, String idElement) {
        assertTrue(members.stream().anyMatch(member -> expectedName.equals(member.get(nameElement))
                        && member.get(idElement) != null && !member.get(idElement).isBlank()),
                () -> expectedName + " should have a non-blank " + idElement + "; members were: " + members);
    }
}
