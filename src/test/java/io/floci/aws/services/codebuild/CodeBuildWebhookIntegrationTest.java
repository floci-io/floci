package io.floci.aws.services.codebuild;

import io.floci.aws.core.common.LinkSigner;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.TestAccounts;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.services.codebuild.CodeBuildRequests.REGION;
import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.anEmptyMap;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/** Webhooks over HTTP, with the answers AWS was recorded giving, and the builds deliveries to them start. */
@QuarkusTest
class CodeBuildWebhookIntegrationTest {

    private static final String GROUPS = "[[{\"type\":\"EVENT\",\"pattern\":\"PUSH,PULL_REQUEST_CREATED\","
            + "\"excludeMatchedPattern\":false},{\"type\":\"HEAD_REF\",\"pattern\":\"^refs/heads/功能-.*$\","
            + "\"excludeMatchedPattern\":false}]]";
    private static final List<List<Map<String, Object>>> GROUPS_READ = List.of(List.of(
            Map.of("type", "EVENT", "pattern", "PUSH,PULL_REQUEST_CREATED", "excludeMatchedPattern", false),
            Map.of("type", "HEAD_REF", "pattern", "^refs/heads/功能-.*$", "excludeMatchedPattern", false)));
    private static final String PUSH_PAYLOAD = """
            {"ref":"refs/heads/main","before":"aaa","after":"bbb","sender":{"id":12345},"commits":[]}""";

    private final String account = TestAccounts.randomId();
    private final CodeBuildRequests codeBuild = CodeBuildRequests.of(account);

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aWebhookIsCreatedReadUpdatedAndDeleted() {
        String project = project("GITHUB");
        importGitHubToken();
        ValidatableResponse created = codeBuild.call("CreateWebhook", """
                {"projectName":"%s","manualCreation":true,"filterGroups":%s}""".formatted(project, GROUPS))
                .statusCode(200)
                .body("webhook.filterGroups", equalTo(GROUPS_READ))
                .body("webhook.manualCreation", equalTo(true))
                .body("webhook.status", equalTo("ACTIVE"));
        String payloadUrl = created.extract().path("webhook.payloadUrl");
        String secret = created.extract().path("webhook.secret");

        read(project).body("projects[0].webhook.payloadUrl", equalTo(payloadUrl))
                .body("projects[0].webhook.filterGroups", equalTo(GROUPS_READ))
                .body("projects[0].webhook", not(hasKey("secret")));
        codeBuild.refused("ResourceAlreadyExistsException", "Webhook already exists for this project", "CreateWebhook",
                named(project));
        codeBuild.call("UpdateWebhook", """
                {"projectName":"%s","branchFilter":"main","rotateSecret":false}""".formatted(project)).statusCode(200)
                .body("webhook.branchFilter", equalTo("main"))
                .body("webhook.filterGroups", equalTo(GROUPS_READ))
                .body("webhook", not(hasKey("secret")))
                .body("webhook", not(hasKey("payloadUrl")));
        String rotated = codeBuild.call("UpdateWebhook", """
                {"projectName":"%s","rotateSecret":true}""".formatted(project)).statusCode(200)
                .extract().path("webhook.secret");
        assertNotEquals(secret, rotated);
        read(project).body("projects[0].webhook.payloadUrl", equalTo(payloadUrl));

        codeBuild.call("DeleteWebhook", named(project)).statusCode(200).body("$", anEmptyMap());
        codeBuild.call("DeleteWebhook", named(project)).statusCode(200);
        read(project).body("projects[0]", not(hasKey("webhook")));
        codeBuild.refused("ResourceNotFoundException", "Webhook does not exist for this project", "UpdateWebhook",
                named(project));
        deliver(payloadUrl, "push", PUSH_PAYLOAD, rotated).statusCode(404);
    }

    @Test
    void aGitHubProjectNeedsATokenUnlessItsWebhookIsMadeByHand() {
        String project = project("GITHUB");

        codeBuild.refused("ResourceNotFoundException", "Could not find access token for server type github",
                "CreateWebhook", named(project));
        codeBuild.call("CreateWebhook", """
                {"projectName":"%s","manualCreation":true}""".formatted(project)).statusCode(200);
        codeBuild.refused("ResourceNotFoundException",
                "Access token not found in CodeBuild project for server type github", "UpdateWebhook", """
                {"projectName":"%s","branchFilter":"main"}""".formatted(project));
        read(project).body("projects[0].webhook", not(hasKey("branchFilter")));
        importGitHubToken();
        codeBuild.call("UpdateWebhook", """
                {"projectName":"%s","branchFilter":"main"}""".formatted(project)).statusCode(200);
    }

    @Test
    void aProjectWithoutASourceTakesTheWebhookOfABuildkiteRunnerAlone() {
        String project = project("NO_SOURCE");

        codeBuild.refused("InvalidInputException", "Invalid build type provided for NO_SOURCE type webhook",
                "CreateWebhook", named(project));
        read(project).body("projects[0]", not(hasKey("webhook")));
        codeBuild.call("CreateWebhook", """
                {"projectName":"%s","buildType":"RUNNER_BUILDKITE_BUILD",
                 "filterGroups":[[{"type":"EVENT","pattern":"WORKFLOW_JOB_QUEUED"}]]}""".formatted(project))
                .statusCode(200)
                .body("webhook.payloadUrl", startsWith("http"));
        codeBuild.call("UpdateWebhook", named(project)).statusCode(200)
                .body("webhook.buildType", equalTo("RUNNER_BUILDKITE_BUILD"));
    }

    @Test
    void aBitbucketWebhookHasNoSecret() {
        String project = project("BITBUCKET");

        codeBuild.call("CreateWebhook", named(project)).statusCode(200).body("webhook", not(hasKey("secret")));
        codeBuild.call("UpdateWebhook", """
                {"projectName":"%s","rotateSecret":true}""".formatted(project)).statusCode(200)
                .body("webhook", not(hasKey("secret")));
    }

    @Test
    void aProjectThatDoesNotExistIsRefused() {
        for (String action : List.of("CreateWebhook", "UpdateWebhook", "DeleteWebhook")) {
            codeBuild.refused("ResourceNotFoundException", "Project does not exist", action, named("missing-project"));
        }
    }

    /** The project's role does not exist, so the build ends before it needs a container. */
    @Test
    void aSignedPushStartsABuildOfItsCommit() {
        String project = project("GITHUB_ENTERPRISE");
        ValidatableResponse created = codeBuild.call("CreateWebhook", named(project)).statusCode(200);
        String payloadUrl = created.extract().path("webhook.payloadUrl");
        String secret = created.extract().path("webhook.secret");

        deliver(payloadUrl, "push", PUSH_PAYLOAD, "another secret").statusCode(403);
        given().header("X-GitHub-Event", "push").contentType("application/json").body(PUSH_PAYLOAD)
                .urlEncodingEnabled(false).post(local(payloadUrl)).then().statusCode(403);
        deliver(payloadUrl, "ping", "{}", secret).statusCode(200)
                .body("message", equalTo("No build started: the event starts none"));
        deliver(payloadUrl, "push", "ref=main", secret).statusCode(400);
        codeBuild.call("ListBuildsForProject", named(project)).statusCode(200).body("ids", equalTo(List.of()));

        String id = deliver(payloadUrl, "push", PUSH_PAYLOAD, secret).statusCode(200)
                .body("message", equalTo("Build started")).extract().path("buildId");
        codeBuild.call("BatchGetBuilds", ids(id)).statusCode(200)
                .body("builds[0].projectName", equalTo(project))
                .body("builds[0].initiator", equalTo("GitHub-Hookshot/test"))
                .body("builds[0].sourceVersion", equalTo("bbb"))
                .body("builds[0].resolvedSourceVersion", equalTo("bbb"));

        await().until(() -> codeBuild.call("BatchGetBuilds", ids(id)).extract().path("builds[0].buildComplete"));
        String arn = "arn:aws:codebuild:" + REGION + ":" + account + ":build/";
        for (String foreign : List.of(arn.replace(REGION, "eu-west-1"),
                arn.replace(account, TestAccounts.randomId()))) {
            codeBuild.call("BatchDeleteBuilds", ids(foreign + id)).statusCode(400)
                    .body("__type", equalTo("InvalidInputException"));
        }
        codeBuild.call("BatchGetBuilds", ids(id)).statusCode(200).body("builds[0].id", equalTo(id));
        codeBuild.call("BatchDeleteBuilds", ids(id)).statusCode(200)
                .body("buildsDeleted", equalTo(List.of(arn + id)))
                .body("buildsNotDeleted", equalTo(List.of()));
        codeBuild.call("BatchGetBuilds", ids(id)).statusCode(200).body("buildsNotFound", equalTo(List.of(id)));
        // AWS answers an id no build ever had as deleted.
        codeBuild.call("BatchDeleteBuilds", ids(project + ":never")).statusCode(200)
                .body("buildsDeleted", equalTo(List.of(arn + project + ":never")));
    }

    @Test
    void aPullRequestWaitsForApprovalUnlessTheWebhookNeedsNone() {
        String project = project("GITHUB_ENTERPRISE");
        ValidatableResponse created = codeBuild.call("CreateWebhook", named(project)).statusCode(200);
        String payloadUrl = created.extract().path("webhook.payloadUrl");
        String secret = created.extract().path("webhook.secret");
        String payload = """
                {"action":"opened","pull_request":{"number":42,"author_association":"%s",
                 "head":{"ref":"topic","sha":"ccc","repo":{"full_name":"%s/demo"}},
                 "base":{"ref":"main","repo":{"full_name":"acme/demo"}}}}""";
        String approval = "No build started: the pull request needs approval; set requiresCommentApproval to DISABLED "
                + "to build it";

        deliver(payloadUrl, "pull_request", payload.formatted("CONTRIBUTOR", "acme"), secret).statusCode(200)
                .body("message", equalTo(approval));
        deliver(payloadUrl, "pull_request", payload.formatted("OWNER", "acme"), secret).statusCode(200)
                .body("message", equalTo("Build started"));
        policy(project, "FORK_PULL_REQUESTS");
        deliver(payloadUrl, "pull_request", payload.formatted("CONTRIBUTOR", "fork"), secret).statusCode(200)
                .body("message", equalTo(approval));
        deliver(payloadUrl, "pull_request", payload.formatted("CONTRIBUTOR", "acme"), secret).statusCode(200)
                .body("message", equalTo("Build started"));
        policy(project, "DISABLED");
        String id = deliver(payloadUrl, "pull_request", payload.formatted("CONTRIBUTOR", "fork"), secret)
                .statusCode(200).body("message", equalTo("Build started")).extract().path("buildId");
        codeBuild.call("BatchGetBuilds", ids(id)).body("builds[0].sourceVersion", equalTo("pr/42"));
    }

    private void policy(String project, String requiresCommentApproval) {
        codeBuild.call("UpdateWebhook", """
                {"projectName":"%s","pullRequestBuildPolicy":{"requiresCommentApproval":"%s"}}"""
                .formatted(project, requiresCommentApproval)).statusCode(200)
                .body("webhook.pullRequestBuildPolicy.requiresCommentApproval", equalTo(requiresCommentApproval));
    }

    private static ValidatableResponse deliver(String payloadUrl, String event, String payload, String secret) {
        String signature = new LinkSigner(secret.getBytes(StandardCharsets.UTF_8)).sign(payload);
        return given().header("X-GitHub-Event", event)
                .header("X-Hub-Signature-256", "sha256=" + signature)
                .header("User-Agent", "GitHub-Hookshot/test")
                .contentType("application/json").body(payload)
                .urlEncodingEnabled(false)
                .post(local(payloadUrl)).then();
    }

    /** The URL on the port this test's application listens on. */
    private static String local(String payloadUrl) {
        return payloadUrl.substring(payloadUrl.indexOf("/_floci/"));
    }

    private void importGitHubToken() {
        String arn = codeBuild.call("ImportSourceCredentials", """
                {"serverType":"GITHUB","authType":"PERSONAL_ACCESS_TOKEN","token":"placeholder"}""")
                .statusCode(200).extract().path("arn");
        cleanup.register(() -> codeBuild.call("DeleteSourceCredentials", "{\"arn\":\"" + arn + "\"}").statusCode(200));
    }

    private String project(String sourceType) {
        String name = "webhook-" + UUID.randomUUID();
        codeBuild.call("CreateProject", """
                {"name":"%s","source":{"type":"%s","location":"https://github.com/acme/demo.git",
                 "buildspec":"version: 0.2"},"artifacts":{"type":"NO_ARTIFACTS"},
                 "environment":{"type":"LINUX_CONTAINER","image":"alpine","computeType":"BUILD_GENERAL1_SMALL"},
                 "serviceRole":"arn:aws:iam::%s:role/missing"}""".formatted(name, sourceType, account))
                .statusCode(200);
        cleanup.register(() -> codeBuild.call("DeleteProject", "{\"name\":\"" + name + "\"}").statusCode(200));
        return name;
    }

    private ValidatableResponse read(String project) {
        return codeBuild.call("BatchGetProjects", "{\"names\":[\"" + project + "\"]}").statusCode(200);
    }

    private static String named(String project) {
        return "{\"projectName\":\"" + project + "\"}";
    }

    private static String ids(String id) {
        return "{\"ids\":[\"" + id + "\"]}";
    }
}
