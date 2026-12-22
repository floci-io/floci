package io.floci.aws.services.iam;

import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import static io.floci.aws.services.iam.IamWordingRequests.expectError;
import static io.floci.aws.services.iam.IamWordingRequests.iam;
import static io.floci.aws.services.iam.IamWordingRequests.unique;
import static io.floci.aws.testing.IamTestPolicies.IDENTITY_POLICY;
import static io.floci.aws.testing.IamTestPolicies.TRUST_POLICY;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;

/**
 * The shape of {@code Statement} in a policy document a write is handed: one statement object or a
 * list of them, and a managed policy's list names at least one.
 */
@QuarkusTest
class IamPolicyStatementShapeIntegrationTest {

    private static final String SYNTAX = "Syntax errors in policy.";

    private static final String STATEMENT_IS_A_STRING = "{\"Version\":\"2012-10-17\",\"Statement\":\"nope\"}";
    private static final String STATEMENT_LIST_IS_EMPTY = "{\"Version\":\"2012-10-17\",\"Statement\":[]}";
    private static final String INVALID_EFFECT = "{\"Version\":\"2012-10-17\",\"Statement\":"
            + "[{\"Effect\":\"Maybe\",\"Action\":\"iam:GetUser\",\"Resource\":\"*\"}]}";

    private static final String CASE_VARIANT_EFFECT = INVALID_EFFECT.replace("Maybe", "allow");

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private static void expectMalformed(RequestSpecification request, String sentence) {
        expectError(request, 400, "MalformedPolicyDocument", sentence);
    }

    private static void expectOk(RequestSpecification request) {
        request.when().post("/").then().statusCode(200);
    }

    private String create(String action, String nameParam, String prefix, String... extra) {
        String name = unique(prefix);
        RequestSpecification request = iam(action).formParam(nameParam, name);
        for (int i = 0; i < extra.length; i += 2) {
            request.formParam(extra[i], extra[i + 1]);
        }
        expectOk(request);
        String deleteAction = "Delete" + action.substring("Create".length());
        cleanup.register(() -> iam(deleteAction).formParam(nameParam, name).when().post("/").then().statusCode(200));
        return name;
    }

    /** A string where Statement belongs is refused on all three inline holders, and nothing is stored. */
    @Test
    void inlinePolicyWhoseStatementIsAStringIsRefusedOnEveryHolder() {
        String user = create("CreateUser", "UserName", "shape-user");
        String group = create("CreateGroup", "GroupName", "shape-group");
        String role = create("CreateRole", "RoleName", "shape-role", "AssumeRolePolicyDocument", TRUST_POLICY);
        String[][] holders = {
            {"PutUserPolicy", "UserName", user, "ListUserPolicies"},
            {"PutGroupPolicy", "GroupName", group, "ListGroupPolicies"},
            {"PutRolePolicy", "RoleName", role, "ListRolePolicies"},
        };
        for (String[] h : holders) {
            expectMalformed(iam(h[0]).formParam(h[1], h[2]).formParam("PolicyName", "bad")
                    .formParam("PolicyDocument", STATEMENT_IS_A_STRING), SYNTAX);
            expectMalformed(iam(h[0]).formParam(h[1], h[2]).formParam("PolicyName", "bad")
                    .formParam("PolicyDocument", INVALID_EFFECT), SYNTAX);
            expectMalformed(iam(h[0]).formParam(h[1], h[2]).formParam("PolicyName", "bad")
                    .formParam("PolicyDocument", CASE_VARIANT_EFFECT), "The policy failed legacy parsing");
            iam(h[3]).formParam(h[1], h[2]).when().post("/").then().statusCode(200)
                    .body(not(containsString("<member>bad</member>")));
            expectOk(iam(h[0]).formParam(h[1], h[2]).formParam("PolicyName", "good")
                    .formParam("PolicyDocument", IDENTITY_POLICY));
            cleanup.register(() -> iam(h[0].replace("Put", "Delete")).formParam(h[1], h[2])
                    .formParam("PolicyName", "good").when().post("/").then().statusCode(200));
        }
    }

    /** A managed policy needs a statement: an empty list is refused on create and on a new version. */
    @Test
    void managedPolicyWithAnEmptyStatementListIsRefused() {
        String refused = unique("shape-empty");
        expectMalformed(iam("CreatePolicy").formParam("PolicyName", refused)
                .formParam("PolicyDocument", STATEMENT_LIST_IS_EMPTY), SYNTAX);
        String refusedString = unique("shape-string");
        expectMalformed(iam("CreatePolicy").formParam("PolicyName", refusedString)
                .formParam("PolicyDocument", STATEMENT_IS_A_STRING), SYNTAX);

        String name = unique("shape-version");
        String arn = iam("CreatePolicy").formParam("PolicyName", name).formParam("PolicyDocument", IDENTITY_POLICY)
            .when().post("/").then().statusCode(200).extract().xmlPath()
            .getString("CreatePolicyResponse.CreatePolicyResult.Policy.Arn");
        cleanup.register(() -> iam("DeletePolicy").formParam("PolicyArn", arn).when().post("/").then().statusCode(200));
        expectMalformed(iam("CreatePolicyVersion").formParam("PolicyArn", arn)
                .formParam("PolicyDocument", STATEMENT_LIST_IS_EMPTY), SYNTAX);
        iam("ListPolicyVersions").formParam("PolicyArn", arn).when().post("/").then().statusCode(200)
                .body(containsString("<VersionId>v1</VersionId>"), not(containsString("<VersionId>v2</VersionId>")));
        // the refused creates stored nothing: their own ARNs are not found
        for (String missing : new String[] {refused, refusedString}) {
            iam("GetPolicy").formParam("PolicyArn", arn.replace(name, missing)).when().post("/").then()
                    .statusCode(404).body(containsString("NoSuchEntity"));
        }
    }

    /** The other malformed shapes the suite asserts, on CreatePolicy, and a valid document still works. */
    @Test
    void otherMalformedShapesAreRefusedAndAValidDocumentStillWorks() {
        expectMalformed(iam("CreatePolicy").formParam("PolicyName", unique("shape-json"))
                .formParam("PolicyDocument", "{not valid json"), SYNTAX);
        expectMalformed(iam("CreatePolicy").formParam("PolicyName", unique("shape-nostmt"))
                .formParam("PolicyDocument", "{\"Version\":\"2012-10-17\"}"), SYNTAX);
        expectMalformed(iam("CreatePolicy").formParam("PolicyName", unique("shape-effect"))
                .formParam("PolicyDocument", INVALID_EFFECT), SYNTAX);
        expectMalformed(iam("CreatePolicy").formParam("PolicyName", unique("shape-noaction"))
                .formParam("PolicyDocument", "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
                        + "\"Resource\":\"*\"}]}"), "Policy statement must contain actions.");
        expectMalformed(iam("CreatePolicy").formParam("PolicyName", unique("shape-case"))
                .formParam("PolicyDocument", CASE_VARIANT_EFFECT), SYNTAX);
        // a lone statement object is a valid Statement
        String lone = "{\"Version\":\"2012-10-17\",\"Statement\":{\"Effect\":\"Allow\","
                + "\"Action\":\"s3:ListBucket\",\"Resource\":\"*\"}}";
        String arn = iam("CreatePolicy").formParam("PolicyName", unique("shape-lone")).formParam("PolicyDocument", lone)
            .when().post("/").then().statusCode(200).extract().xmlPath()
            .getString("CreatePolicyResponse.CreatePolicyResult.Policy.Arn");
        cleanup.register(() -> iam("DeletePolicy").formParam("PolicyArn", arn).when().post("/").then().statusCode(200));
    }
}
