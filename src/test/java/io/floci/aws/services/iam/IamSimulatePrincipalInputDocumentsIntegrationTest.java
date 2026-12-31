package io.floci.aws.services.iam;

import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.xml.XmlPath;
import io.restassured.path.xml.element.Node;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static io.floci.aws.testing.IamSimulationRequests.answer;
import static io.floci.aws.testing.IamSimulationRequests.level;
import static io.floci.aws.testing.IamSimulationRequests.strings;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The two documents {@code SimulatePrincipalPolicy} takes beside the principal's own policies.
 * {@code PolicyInputList} is "an optional list of additional policy documents to include in the
 * simulation", and a {@code PermissionsBoundaryPolicyInputList} document stands in for the stored
 * boundary: "if a permissions boundary is attached to an entity and you pass in a different
 * permissions boundary policy using this parameter, then the new permissions boundary policy is
 * used for the simulation".
 *
 * <p>Each test asks the same question twice, once with the documents and once without, since what
 * these members change is the answer rather than anything stored. Neither document is attached to
 * the principal, which is why the exclusion list reaches neither.
 */
@QuarkusTest
class IamSimulatePrincipalInputDocumentsIntegrationTest {

    private static final String IAM_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20261109/us-east-1/iam/aws4_request";

    private static final String ACCOUNT = "000000000000";

    private static final String CODE = "ErrorResponse.Error.Code";
    private static final String MESSAGE = "ErrorResponse.Error.Message";

    private static final String RESULT = "SimulatePrincipalPolicyResponse"
            + ".SimulatePrincipalPolicyResult.EvaluationResults.member";
    private static final String DECISION = RESULT + ".EvalDecision";
    private static final String DECISION_DETAILS = ".EvalDecisionDetails";

    private static final String CUSTOM_DECISION = "SimulateCustomPolicyResponse"
            + ".SimulateCustomPolicyResult.EvaluationResults.member.EvalDecision";

    private static final String INPUT = "PolicyInputList.member.";
    private static final String BOUNDARY = "PermissionsBoundaryPolicyInputList.member.";

    private static final String RESOURCE_POLICY = """
            {
              "Version": "2012-10-17",
              "Statement": [{
                "Effect": "%s",
                "Principal": {"AWS": "%s"},
                "Action": "%s",
                "Resource": "%s"
              }]
            }
            """;

    /** One character past the 131072 a policy document is declared with. */
    private static final int PAST_THE_MAXIMUM = 131073;

    /** Everything these tests create outlives the class otherwise: the emulator is shared. */
    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private static RequestSpecification iam(String action) {
        return given().header("Authorization", IAM_AUTH).formParam("Action", action);
    }

    private static String unique(String prefix) {
        return prefix + "-" + System.nanoTime();
    }

    private static String document(String effect, String action) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"" + effect + "\","
                + "\"Action\":\"" + action + "\",\"Resource\":\"*\"}]}";
    }

    private static String allow(String action) {
        return document("Allow", action);
    }

    private static String deny(String action) {
        return document("Deny", action);
    }

    private static String userArn(String userName) {
        return "arn:aws:iam::" + ACCOUNT + ":user/" + userName;
    }

    private String createUser(String prefix) {
        String userName = unique(prefix);
        iam("CreateUser").formParam("UserName", userName).when().post("/").then().statusCode(200);
        cleanup.register(() -> iam("DeleteUser").formParam("UserName", userName)
            .when().post("/").then().statusCode(200));
        return userName;
    }

    private String createPolicy(String prefix, String action) {
        String arn = iam("CreatePolicy").formParam("PolicyName", unique(prefix))
                .formParam("PolicyDocument", allow(action))
            .when().post("/").then().statusCode(200)
                .extract().xmlPath().getString("CreatePolicyResponse.CreatePolicyResult.Policy.Arn");
        cleanup.register(() -> iam("DeletePolicy").formParam("PolicyArn", arn)
            .when().post("/").then().statusCode(200));
        return arn;
    }

    private String attachNewPolicy(String userName, String prefix, String action) {
        String policyArn = createPolicy(prefix, action);
        iam("AttachUserPolicy").formParam("UserName", userName).formParam("PolicyArn", policyArn)
            .when().post("/").then().statusCode(200);
        cleanup.register(() -> iam("DetachUserPolicy").formParam("UserName", userName)
            .formParam("PolicyArn", policyArn).when().post("/").then().statusCode(200));
        return policyArn;
    }

    private String putUserPolicy(String userName, String prefix, String action) {
        String policyName = unique(prefix);
        iam("PutUserPolicy").formParam("UserName", userName).formParam("PolicyName", policyName)
                .formParam("PolicyDocument", allow(action))
            .when().post("/").then().statusCode(200);
        cleanup.register(() -> iam("DeleteUserPolicy").formParam("UserName", userName)
            .formParam("PolicyName", policyName).when().post("/").then().statusCode(200));
        return policyName;
    }

    private String putBoundary(String userName, String action) {
        String boundaryArn = createPolicy("input-boundary", action);
        iam("PutUserPermissionsBoundary").formParam("UserName", userName)
                .formParam("PermissionsBoundary", boundaryArn)
            .when().post("/").then().statusCode(200);
        cleanup.register(() -> iam("DeleteUserPermissionsBoundary").formParam("UserName", userName)
            .when().post("/").then().statusCode(200));
        return boundaryArn;
    }

    private static RequestSpecification simulate(String userName, String action) {
        return simulate(userName, action, "*");
    }

    private static RequestSpecification simulate(String userName, String action, String resource) {
        return iam("SimulatePrincipalPolicy")
                .formParam("PolicySourceArn", userArn(userName))
                .formParam("ActionNames.member.1", action)
                .formParam("ResourceArns.member.1", resource);
    }

    /** The same simulation with every part a {@code PolicyType} can name left out. */
    private static RequestSpecification simulateWithEveryPartExcluded(String userName, String action) {
        return simulate(userName, action)
                .formParam("PolicyExclusionList.member.1.PolicyType", "inline")
                .formParam("PolicyExclusionList.member.2.PolicyType", "aws-managed")
                .formParam("PolicyExclusionList.member.3.PolicyType", "user-managed")
                .formParam("PolicyExclusionList.member.4.PolicyType", "permission-boundary");
    }

    private static String decision(RequestSpecification request) {
        return request.when().post("/").then().statusCode(200)
                .extract().xmlPath().getString(DECISION);
    }

    private static Map<String, String> decisionDetails(XmlPath result, String path) {
        return result.getList(path + DECISION_DETAILS + ".entry", Node.class).stream()
                .collect(Collectors.toMap(entry -> entry.getNode("key").value(),
                        entry -> entry.getNode("value").value()));
    }

    /**
     * AWS's own example for this operation: a user whose policies do not allow the action is
     * allowed it on the strength of an input document alone.
     */
    @Test
    void anInputDocumentAllowsWhatThePrincipalHasNoPolicyFor() {
        String user = createUser("input-allow");

        XmlPath wildcard = answer(simulate(user, "s3:PutObject"));
        assertEquals("implicitDeny", wildcard.getString(DECISION));
        assertEquals(List.of(), strings(wildcard, RESULT + DECISION_DETAILS));
        assertEquals("allowed", decision(simulate(user, "s3:PutObject")
                .formParam(INPUT + "1", allow("s3:PutObject"))));
    }

    /** The documents are additional, so the principal's own policies still decide beside them. */
    @Test
    void thePrincipalsOwnPoliciesCountBesideTheDocument() {
        String user = createUser("input-beside");
        attachNewPolicy(user, "input-reader", "s3:GetObject");

        assertEquals("allowed", decision(simulate(user, "s3:GetObject")
                .formParam(INPUT + "1", allow("s3:PutObject"))));
        assertEquals("allowed", decision(simulate(user, "s3:PutObject")
                .formParam(INPUT + "1", allow("s3:PutObject"))));
    }

    /** A document is evaluated like a policy the principal holds, deny and all. */
    @Test
    void aDocumentsDenyStopsWhatAnAttachedPolicyAllows() {
        String user = createUser("input-deny");
        attachNewPolicy(user, "input-reader", "s3:GetObject");

        assertEquals("allowed", decision(simulate(user, "s3:GetObject")));
        assertEquals("explicitDeny", decision(simulate(user, "s3:GetObject")
                .formParam(INPUT + "1", deny("s3:GetObject"))));
    }

    @Test
    void aResourcePolicyGrantsAndDeniesAccessForAnIamUser() {
        String user = createUser("input-resource-policy");
        String arn = userArn(user);
        String action = "s3:GetObject";
        String resource = "arn:aws:s3:::input-resource-policy/k";
        String allowPolicy = RESOURCE_POLICY.formatted("Allow", arn, action, resource);
        String denyPolicy = RESOURCE_POLICY.formatted("Deny", arn, action, resource);

        String resourceAllow = decision(simulate(user, action, resource)
                .formParam("ResourcePolicy", allowPolicy));

        attachNewPolicy(user, "input-reader", action);
        String resourceDeny = decision(simulate(user, action, resource)
                .formParam("ResourcePolicy", denyPolicy));

        putBoundary(user, "ec2:RunInstances");
        String resourceAllowWithBoundary = decision(simulate(user, action, resource)
                .formParam("ResourcePolicy", allowPolicy));

        String boundedUser = createUser("input-resource-not-principal");
        String boundedUserArn = userArn(boundedUser);
        attachNewPolicy(boundedUser, "input-reader", action);
        putBoundary(boundedUser, action);
        String notPrincipalDenyPolicy = """
                {
                  "Version": "2012-10-17",
                  "Statement": [{
                    "Effect": "Deny",
                    "NotPrincipal": {"AWS": ["arn:aws:iam::%s:root", "%s"]},
                    "Action": "%s",
                    "Resource": "%s"
                  }]
                }
                """.formatted(ACCOUNT, boundedUserArn, action, resource);
        String notPrincipalDenyWithBoundary = decision(simulate(boundedUser, action, resource)
                .formParam("ResourcePolicy", notPrincipalDenyPolicy));

        String conditionalUser = createUser("input-resource-missing-context");
        String conditionalPolicy = """
                {"Version":"2012-10-17","Statement":[{
                  "Effect":"Allow","Principal":{"AWS":"%s"},"Action":"%s","Resource":"%s",
                  "Condition":{"StringEquals":{"aws:SourceVpce":"vpce-1a2b3c4d"}}
                }]}
                """.formatted(userArn(conditionalUser), action, resource);
        XmlPath conditionalResult = answer(simulate(conditionalUser, action, resource)
                .formParam("ResourcePolicy", conditionalPolicy));

        assertAll(
                () -> assertEquals("allowed", resourceAllow, "Resource allow without an identity policy"),
                () -> assertEquals("explicitDeny", resourceDeny, "Resource deny with an identity allow"),
                () -> assertEquals("allowed", resourceAllowWithBoundary, "Resource allow with a boundary implicit deny"),
                () -> assertEquals("explicitDeny", notPrincipalDenyWithBoundary,
                        "NotPrincipal deny for a listed user with a permissions boundary"),
                () -> assertEquals("implicitDeny", conditionalResult.getString(DECISION)),
                () -> assertEquals(List.of("aws:SourceVpce"), strings(conditionalResult,
                        "SimulatePrincipalPolicyResponse.SimulatePrincipalPolicyResult"
                                + ".EvaluationResults.member.MissingContextValues.member")));
    }

    @Test
    void callerAndResourceOwnerDetermineHowResourcePolicyGrantsApply() {
        String david = createUser("David");
        String bobArn = userArn(createUser("Bob"));
        String davidArn = userArn(david);
        String object = "arn:aws:s3:::bucket/k";
        String getObject = "s3:GetObject";
        String queue = "arn:aws:sqs:us-east-1:222222222222:q";
        String otherQueue = "arn:aws:sqs:us-east-1:222222222222:other-q";
        String sendMessage = "sqs:SendMessage";
        String otherOwner = "arn:aws:iam::222222222222:root";
        String objectAllowForDavid = RESOURCE_POLICY.formatted("Allow", davidArn, getObject, object);
        String objectAllowForBob = RESOURCE_POLICY.formatted("Allow", bobArn, getObject, object);
        String queueAllowForDavid = RESOURCE_POLICY.formatted("Allow", davidArn, sendMessage, queue);

        String bobWithDavidsGrant = decision(simulate(david, getObject, object)
                .formParam("CallerArn", bobArn)
                .formParam("ResourcePolicy", objectAllowForDavid));
        String bobWithBobsGrant = decision(simulate(david, getObject, object)
                .formParam("CallerArn", bobArn)
                .formParam("ResourcePolicy", objectAllowForBob));
        XmlPath queueWithResourceAllow = answer(simulate(david, sendMessage, queue)
                .formParam("ResourcePolicy", queueAllowForDavid));
        XmlPath queuesWithOneResourceAllow = answer(simulate(david, sendMessage, queue)
                .formParam("ResourceArns.member.2", otherQueue)
                .formParam("ResourcePolicy", queueAllowForDavid));
        XmlPath objectWithOtherOwner = answer(simulate(david, getObject, object)
                .formParam("ResourceOwner", otherOwner)
                .formParam("ResourcePolicy", objectAllowForDavid));
        XmlPath objectWithDefaultOwner = answer(simulate(david, getObject, object)
                .formParam("ResourcePolicy", objectAllowForDavid));

        attachNewPolicy(david, "input-sqs-sender", sendMessage);
        XmlPath queueWithBothAllows = answer(simulate(david, sendMessage, queue)
                .formParam("ResourcePolicy", queueAllowForDavid));
        XmlPath queueWithScpDeny = answer(simulate(david, sendMessage, queue)
                .formParam("ResourcePolicy", queueAllowForDavid)
                .formParam(level(1), deny(sendMessage)));
        String queueWithIdentityAllow = decision(simulate(david, sendMessage, queue));

        XmlPath queueWithIdentityDeny = answer(simulate(david, sendMessage, queue)
                .formParam(INPUT + "1", deny(sendMessage))
                .formParam("ResourcePolicy", queueAllowForDavid));
        XmlPath queueWithResourceDeny = answer(simulate(david, sendMessage, queue)
                .formParam("ResourcePolicy", RESOURCE_POLICY.formatted("Deny", davidArn, sendMessage, queue)));
        String putObject = "s3:PutObject";
        XmlPath objectWithBoundary = answer(simulate(david, putObject, object)
                .formParam("ResourceOwner", otherOwner)
                .formParam("ResourcePolicy", RESOURCE_POLICY.formatted("Allow", davidArn, putObject, object))
                .formParam(BOUNDARY + "1", allow("iam:*")));

        record CrossAccountCase(String description, XmlPath result, String decision, Map<String, String> details) {}
        List<CrossAccountCase> crossAccountCases = List.of(
                new CrossAccountCase("SQS resource allow without an identity policy", queueWithResourceAllow,
                        "implicitDeny", Map.of("IAM Policy", "implicitDeny", "Resource Policy", "allowed")),
                new CrossAccountCase("SQS identity and resource allow", queueWithBothAllows,
                        "allowed", Map.of("IAM Policy", "allowed", "Resource Policy", "allowed")),
                new CrossAccountCase("S3 resource allow with a cross-account ResourceOwner", objectWithOtherOwner,
                        "implicitDeny", Map.of("IAM Policy", "implicitDeny", "Resource Policy", "allowed")),
                new CrossAccountCase("SQS identity deny with a resource allow", queueWithIdentityDeny,
                        "explicitDeny", Map.of("IAM Policy", "explicitDeny", "Resource Policy", "allowed")),
                new CrossAccountCase("SQS resource deny with an identity allow", queueWithResourceDeny,
                        "explicitDeny", Map.of("IAM Policy", "allowed", "Resource Policy", "explicitDeny")),
                new CrossAccountCase("S3 PutObject resource allow with a boundary", objectWithBoundary,
                        "implicitDeny", Map.of("IAM Policy", "implicitDeny", "Resource Policy", "allowed",
                                "Permissions Boundary Policy", "implicitDeny")));

        String resources = RESULT + ".ResourceSpecificResults.member";
        assertAll(
                () -> assertEquals("implicitDeny", bobWithDavidsGrant,
                        "CallerArn Bob with a resource policy that grants access to David"),
                () -> assertEquals("allowed", bobWithBobsGrant,
                        "CallerArn Bob with a resource policy that grants access to Bob"),
                () -> assertEquals("allowed", objectWithDefaultOwner.getString(DECISION),
                        "S3 object with a resource allow and the default ResourceOwner"),
                () -> assertEquals(List.of(""), strings(objectWithDefaultOwner, RESULT + DECISION_DETAILS),
                        "Same-account named resource has empty decision details"),
                () -> assertEquals("allowed", queueWithIdentityAllow,
                        "Cross-account SQS ARN with an identity allow and no ResourcePolicy"),
                () -> assertAll("Two cross-account queues with one resource policy grant",
                        () -> assertEquals(List.of("implicitDeny"), strings(queuesWithOneResourceAllow, DECISION)),
                        () -> assertEquals(Map.of("IAM Policy", "implicitDeny", "Resource Policy", "implicitDeny"),
                                decisionDetails(queuesWithOneResourceAllow, RESULT), "top-level details"),
                        () -> assertEquals("allowed", decisionDetails(queuesWithOneResourceAllow,
                                resources + ".find { it.EvalResourceName == '" + queue + "' }")
                                .get("Resource Policy"), "resource policy decision for the granted queue"),
                        () -> assertEquals("implicitDeny", decisionDetails(queuesWithOneResourceAllow,
                                resources + ".find { it.EvalResourceName == '" + otherQueue + "' }")
                                .get("Resource Policy"), "resource policy decision for the other queue")),
                () -> assertAll("Cross-account queue denied by an SCP",
                        () -> assertEquals(List.of("explicitDeny"), strings(queueWithScpDeny, DECISION)),
                        () -> assertEquals(List.of(), strings(queueWithScpDeny, RESULT + DECISION_DETAILS),
                                "top-level details element is absent"),
                        () -> assertEquals(List.of(), strings(queueWithScpDeny, resources + DECISION_DETAILS),
                                "per-resource details element is absent")),
                () -> assertAll(crossAccountCases.stream().map(row -> () -> assertAll(row.description(),
                        () -> assertEquals(row.decision(), row.result().getString(DECISION), "overall decision"),
                        () -> assertEquals(row.details(), decisionDetails(row.result(), RESULT), "top-level details"),
                        () -> assertEquals(row.details(),
                                decisionDetails(row.result(), RESULT + ".ResourceSpecificResults.member"),
                                "per-resource details")))),
                () -> simulate(david, getObject)
                        .formParam("CallerArn", "")
                    .when().post("/").then().statusCode(400)
                        .body(CODE, equalTo("ValidationError"))
                        .body(MESSAGE, equalTo("1 validation error detected: Value '' at 'callerArn' failed to"
                                + " satisfy constraint: Member must have length greater than or equal to 1")));
    }

    /** Every index the request numbers is read, the bare spelling and a gap among them. */
    @Test
    void everyDocumentTheRequestNumbersIsRead() {
        String user = createUser("input-indices");

        assertEquals("allowed", decision(simulate(user, "ec2:RunInstances")
                .formParam(INPUT + "1", allow("s3:GetObject"))
                .formParam(INPUT + "2", allow("ec2:RunInstances"))));
        assertEquals("allowed", decision(simulate(user, "ec2:RunInstances")
                .formParam(INPUT + "1", allow("s3:GetObject"))
                .formParam(INPUT + "3", allow("ec2:RunInstances"))));
        assertEquals("allowed", decision(simulate(user, "s3:PutObject")
                .formParam("PolicyInputList.1", allow("s3:PutObject"))));
    }

    /**
     * "An IAM entity can only have one permissions boundary in effect at a time": a boundary
     * handed in replaces the stored one rather than joining it, so the action the stored boundary
     * refused is allowed and the one it allowed is not.
     */
    @Test
    void aBoundaryHandedInStandsInForTheStoredOne() {
        String user = createUser("input-boundary-swap");
        attachNewPolicy(user, "input-reader", "s3:GetObject");
        attachNewPolicy(user, "input-runner", "ec2:RunInstances");
        putBoundary(user, "ec2:RunInstances");

        assertEquals("implicitDeny", decision(simulate(user, "s3:GetObject")));
        assertEquals("allowed", decision(simulate(user, "s3:GetObject")
                .formParam(BOUNDARY + "1", allow("s3:GetObject"))));
        assertEquals("implicitDeny", decision(simulate(user, "ec2:RunInstances")
                .formParam(BOUNDARY + "1", allow("s3:GetObject"))));
    }

    /** The member is "the IAM permissions boundary policy to simulate", stored one or not. */
    @Test
    void aBoundaryHandedInAppliesWhenNoneIsStored() {
        String user = createUser("input-boundary-only");
        attachNewPolicy(user, "input-reader", "s3:GetObject");

        assertEquals("allowed", decision(simulate(user, "s3:GetObject")));
        assertEquals("implicitDeny", decision(simulate(user, "s3:GetObject")
                .formParam(BOUNDARY + "1", allow("ec2:RunInstances"))));
        assertEquals("implicitDeny", decision(simulate(user, "s3:GetObject")
                .formParam("PermissionsBoundaryPolicyInputList.1", allow("ec2:RunInstances"))));
    }

    /**
     * "You can input only one permissions boundary when you pass a policy to this operation", so
     * the first document decides and the rest are left out, whichever way round they arrive.
     */
    @Test
    void onlyTheFirstBoundaryDocumentIsApplied() {
        String user = createUser("input-boundary-first");
        attachNewPolicy(user, "input-reader", "s3:GetObject");

        assertEquals("allowed", decision(simulate(user, "s3:GetObject")
                .formParam(BOUNDARY + "1", allow("s3:GetObject"))
                .formParam(BOUNDARY + "2", allow("ec2:RunInstances"))));
        assertEquals("implicitDeny", decision(simulate(user, "s3:GetObject")
                .formParam(BOUNDARY + "1", allow("ec2:RunInstances"))
                .formParam(BOUNDARY + "2", allow("s3:GetObject"))));
    }

    /** Both simulators read that one boundary document through the same reader. */
    @Test
    void theCustomSimulatorReadsItsBoundaryTheSameWay() {
        String decision = iam("SimulateCustomPolicy")
                .formParam("PolicyInputList.member.1", allow("s3:GetObject"))
                .formParam("ActionNames.member.1", "s3:GetObject")
                .formParam("ResourceArns.member.1", "*")
                .formParam(BOUNDARY + "1", allow("ec2:RunInstances"))
                .formParam(BOUNDARY + "2", allow("s3:GetObject"))
            .when().post("/").then().statusCode(200)
                .extract().xmlPath().getString(CUSTOM_DECISION);

        assertEquals("implicitDeny", decision);
    }

    /**
     * {@code PolicyExclusionList} names the policies "actually attached to the principal", and a
     * document the request handed in is attached to nothing: a simulation that leaves out every
     * part a type can name still carries it, and a boundary handed in still holds the simulation
     * down even where the stored boundary was excluded.
     */
    @Test
    void noExclusionIdentifierReachesWhatTheRequestHandedIn() {
        String user = createUser("input-exclusion");
        attachNewPolicy(user, "input-reader", "s3:GetObject");
        putUserPolicy(user, "input-own", "s3:GetObject");
        putBoundary(user, "s3:GetObject");

        assertEquals("implicitDeny", decision(simulateWithEveryPartExcluded(user, "s3:GetObject")));
        assertEquals("allowed", decision(simulateWithEveryPartExcluded(user, "s3:GetObject")
                .formParam(INPUT + "1", allow("s3:GetObject"))));
        assertEquals("implicitDeny", decision(simulateWithEveryPartExcluded(user, "s3:GetObject")
                .formParam(INPUT + "1", allow("s3:GetObject"))
                .formParam(BOUNDARY + "1", allow("ec2:RunInstances"))));
    }

    /**
     * The constraints ahead of the operation hold either document to the shape the model declares
     * for a policy document, so one past the declared maximum is answered before the simulation
     * runs rather than parsed into a document that matches nothing. Each list is answered as one value, in the
     * whole-list form AWS's evaluation suite records for the simulators' policy lists.
     */
    @Test
    void eitherDocumentIsHeldToTheShapeTheModelDeclares() {
        String user = createUser("input-shape");

        simulate(user, "s3:GetObject")
                .formParam(BOUNDARY + "1", "a".repeat(PAST_THE_MAXIMUM))
            .when().post("/").then().statusCode(400)
                .body(CODE, equalTo("ValidationError"))
                .body(MESSAGE, containsString("' at 'permissionsBoundaryPolicyInputList' failed to satisfy constraint:"
                        + " Member must satisfy constraint: [Member must have length less than or equal to"));

        simulate(user, "s3:GetObject")
                .formParam(INPUT + "2", "a".repeat(PAST_THE_MAXIMUM))
            .when().post("/").then().statusCode(400)
                .body(CODE, equalTo("ValidationError"))
                .body(MESSAGE, containsString("' at 'policyInputList' failed to satisfy constraint:"
                        + " Member must satisfy constraint: [Member must have length less than or equal to"));
    }

    /** The custom simulator requires the list, which the walk answers as the required member. */
    @Test
    void theCustomSimulatorAnswersAnAbsentListAsTheRequiredMember() {
        iam("SimulateCustomPolicy")
                .formParam("ActionNames.member.1", "s3:GetObject")
            .when().post("/").then().statusCode(400)
                .body(CODE, equalTo("ValidationError"))
                .body(MESSAGE, equalTo("1 validation error detected: Value at 'policyInputList' failed to satisfy"
                        + " constraint: Member must not be null"));
    }
}
