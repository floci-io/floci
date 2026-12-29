package io.floci.aws.services.codebuild;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.TestAccounts;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.UUID;

import static io.floci.aws.services.codebuild.CodeBuildRequests.REGION;
import static org.hamcrest.Matchers.anEmptyMap;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** Resource policies, visibility and the project cache over HTTP, with the answers AWS was recorded giving. */
@QuarkusTest
class CodeBuildResourcePolicyIntegrationTest {

    private static final String NO_POLICY = "Resource ARN resource policy does not exist";

    private final String account = TestAccounts.randomId();
    private final CodeBuildRequests codeBuild = CodeBuildRequests.of(account);

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aPolicyIsPutReplacedReadAndDeleted() {
        String arn = reportGroup("policy-" + UUID.randomUUID());
        codeBuild.refused("ResourceNotFoundException", NO_POLICY, "GetResourcePolicy", on(arn));

        String first = policy("codebuild:BatchGetReportGroups", arn);
        put(arn, first).statusCode(200).body("resourceArn", equalTo(arn));
        codeBuild.call("GetResourcePolicy", on(arn)).statusCode(200).body("policy", equalTo(first));
        String second = policy("codebuild:BatchGetReports", arn);
        put(arn, second).statusCode(200);
        codeBuild.call("GetResourcePolicy", on(arn)).statusCode(200).body("policy", equalTo(second));

        codeBuild.call("DeleteResourcePolicy", on(arn)).statusCode(200).body("$", anEmptyMap());
        codeBuild.call("DeleteResourcePolicy", on(arn)).statusCode(200);
        codeBuild.refused("ResourceNotFoundException", NO_POLICY, "GetResourcePolicy", on(arn));
    }

    @Test
    void aPolicyThatSharesMoreThanReadsIsRefusedAndChangesNothing() {
        String group = reportGroup("write-" + UUID.randomUUID());
        String project = project();

        assertRefusedPolicy("ReportGroup", group, "codebuild:DeleteReportGroup");
        assertRefusedPolicy("ReportGroup", group, "codebuild:BatchGetProjects");
        assertRefusedPolicy("Project", project, "codebuild:*");
        codeBuild.refused("ResourceNotFoundException", NO_POLICY, "GetResourcePolicy", on(group));
        put(project, policy("codebuild:BatchGetProjects", project)).statusCode(200);
        for (String unparsable : List.of(" ", "{not json", "[]", "{\"Version\":\"2012-10-17\"}")) {
            put(group, unparsable).statusCode(400).body("__type", equalTo("InvalidInputException"))
                    .body("message", equalTo("Problem parsing given policy"));
        }
    }

    @Test
    void aPolicyIsOfAStoredProjectOrReportGroupAlone() {
        String bucket = "arn:aws:s3:::not-codebuild";
        put(bucket, policy("codebuild:BatchGetProjects", bucket)).statusCode(400)
                .body("message", equalTo("Resource ARN is invalid"));
        codeBuild.refused("InvalidInputException", "Resource ARN is invalid", "GetResourcePolicy", on(bucket));
        String missing = "arn:aws:codebuild:" + REGION + ":" + account + ":report-group/missing";
        codeBuild.refused("ResourceNotFoundException", "Resource ARN does not exist", "DeleteResourcePolicy",
                on(missing));
        String elsewhere = project().replace(account, TestAccounts.randomId());
        put(elsewhere, policy("codebuild:BatchGetProjects", elsewhere)).statusCode(400)
                .body("message", equalTo("Resource ARN does not exist"));
    }

    @Test
    void aNewReportGroupHasNoPolicyOfTheOneDeletedUnderItsName() {
        String name = "again-" + UUID.randomUUID();
        String arn = createReportGroup(name);
        put(arn, policy("codebuild:BatchGetReportGroups", arn)).statusCode(200);
        codeBuild.call("DeleteReportGroup", "{\"arn\":\"" + arn + "\"}").statusCode(200);

        reportGroup(name);

        codeBuild.refused("ResourceNotFoundException", NO_POLICY, "GetResourcePolicy", on(arn));
    }

    @Test
    void aProjectIsMadePublicAndPrivateAgain() {
        String arn = project();
        read(arn).body("projects[0].projectVisibility", equalTo("PRIVATE"))
                .body("projects[0]", not(hasKey("publicProjectAlias")));

        String role = "arn:aws:iam::" + account + ":role/public-builds";
        String alias = codeBuild.call("UpdateProjectVisibility", """
                {"projectArn":"%s","projectVisibility":"PUBLIC_READ","resourceAccessRole":"%s"}"""
                .formatted(arn, role)).statusCode(200)
                .body("projectArn", equalTo(arn))
                .body("projectVisibility", equalTo("PUBLIC_READ"))
                .body("publicProjectAlias", matchesPattern(".+"))
                .extract().path("publicProjectAlias");
        read(arn).body("projects[0].projectVisibility", equalTo("PUBLIC_READ"))
                .body("projects[0].publicProjectAlias", equalTo(alias))
                .body("projects[0].resourceAccessRole", equalTo(role));
        codeBuild.refused("InvalidInputException", "1 validation error detected: Value 'OPEN' at "
                + "'projectVisibility' failed to satisfy constraint: Member must satisfy enum value set: "
                + "[PRIVATE, PUBLIC_READ]",
                "UpdateProjectVisibility", """
                {"projectArn":"%s","projectVisibility":"OPEN"}""".formatted(arn));
        codeBuild.call("UpdateProjectVisibility", """
                {"projectArn":"%s","projectVisibility":"PRIVATE"}""".formatted(arn)).statusCode(200)
                .body("projectVisibility", equalTo("PRIVATE"));
        read(arn).body("projects[0].projectVisibility", equalTo("PRIVATE"));
    }

    @Test
    void theCacheOfAStoredProjectIsReset() {
        String arn = project();
        String name = arn.substring(arn.indexOf('/') + 1);

        codeBuild.call("InvalidateProjectCache", "{\"projectName\":\"" + name + "\"}").statusCode(200)
                .body("$", anEmptyMap());
        codeBuild.refused("ResourceNotFoundException", "Project does not exist: missing.", "InvalidateProjectCache",
                "{\"projectName\":\"missing\"}");
        codeBuild.refused("InvalidInputException", "The input build ID list cannot be empty.", "BatchDeleteBuilds",
                "{\"ids\":[]}");
    }

    private void assertRefusedPolicy(String label, String arn, String action) {
        ValidatableResponse response = put(arn, policy(action, arn)).statusCode(400)
                .body("__type", equalTo("InvalidInputException"));
        assertEquals("Proposed policy was not valid: InvalidPolicy: Input policy containing action that is not "
                + "allowed for resource type codebuild:" + label, response.extract().path("message"), action);
    }

    private String policy(String action, String resource) {
        return """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"AWS":"%s"},\
                "Action":["%s"],"Resource":"%s"}]}""".formatted(account, action, resource);
    }

    private ValidatableResponse put(String arn, String policy) {
        ObjectNode request = JacksonConfig.jsonMapper().createObjectNode().put("resourceArn", arn)
                .put("policy", policy);
        return codeBuild.call("PutResourcePolicy", request.toString());
    }

    private String reportGroup(String name) {
        String arn = createReportGroup(name);
        cleanup.register(() -> codeBuild.call("DeleteReportGroup", "{\"arn\":\"" + arn + "\"}").statusCode(200));
        return arn;
    }

    private String createReportGroup(String name) {
        return codeBuild.call("CreateReportGroup", """
                {"name":"%s","type":"TEST","exportConfig":{"exportConfigType":"NO_EXPORT"}}""".formatted(name))
                .statusCode(200).extract().path("reportGroup.arn");
    }

    private String project() {
        String name = "policy-" + UUID.randomUUID();
        String arn = codeBuild.call("CreateProject", """
                {"name":"%s","source":{"type":"NO_SOURCE","buildspec":"version: 0.2"},
                 "artifacts":{"type":"NO_ARTIFACTS"},"environment":{"type":"LINUX_CONTAINER","image":"alpine",
                 "computeType":"BUILD_GENERAL1_SMALL"},"serviceRole":"arn:aws:iam::%s:role/builds"}"""
                .formatted(name, account)).statusCode(200).extract().path("project.arn");
        cleanup.register(() -> codeBuild.call("DeleteProject", "{\"name\":\"" + name + "\"}").statusCode(200));
        return arn;
    }

    private ValidatableResponse read(String arn) {
        return codeBuild.call("BatchGetProjects", "{\"names\":[\"" + arn + "\"]}").statusCode(200);
    }

    private static String on(String arn) {
        return "{\"resourceArn\":\"" + arn + "\"}";
    }
}
