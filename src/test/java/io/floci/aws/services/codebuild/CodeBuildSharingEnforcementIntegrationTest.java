package io.floci.aws.services.codebuild;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.LinkSigner;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.TestAccounts;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.nio.charset.StandardCharsets;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

/** What a stored resource policy allows, and that a delivery needs its signature and no AWS credentials. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CodeBuildSharingEnforcementIntegrationTest {

    @TestHTTPResource("/")
    static URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aUserWithoutAPolicyReadsTheProjectWhosePolicyNamesIt() {
        String account = TestAccounts.randomId();
        CodeBuildRequests root = new CodeBuildRequests(auth(account, "codebuild"));
        String user = uniqueName("codebuild-sharing");
        EnforcementFixtures.UserCredentials credentials =
                EnforcementFixtures.createUser(cleanup, endpoint.getPort(), auth(account, "iam"), user);
        CodeBuildRequests caller = new CodeBuildRequests(auth(credentials.accessKeyId(), "codebuild"));
        String name = uniqueName("shared");
        String arn = project(root, account, name);
        String read = "{\"names\":[\"" + name + "\"]}";
        caller.call("BatchGetProjects", read).statusCode(400)
                .body("__type", equalTo("AccessDeniedException"));

        String policy = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                "Principal":{"AWS":"arn:aws:iam::%s:user/%s"},"Action":"codebuild:BatchGetProjects",
                "Resource":"%s"}]}""".formatted(account, user, arn);
        root.call("PutResourcePolicy", JacksonConfig.jsonMapper().createObjectNode()
                .put("resourceArn", arn).put("policy", policy).toString()).statusCode(200);

        caller.call("BatchGetProjects", read).statusCode(200)
                .body("projects[0].arn", equalTo(arn));
        caller.call("InvalidateProjectCache", "{\"projectName\":\"" + name + "\"}")
                .statusCode(400)
                .body("__type", equalTo("AccessDeniedException"));
        root.call("DeleteResourcePolicy", "{\"resourceArn\":\"" + arn + "\"}").statusCode(200);
        caller.call("BatchGetProjects", read).statusCode(400)
                .body("__type", equalTo("AccessDeniedException"));
    }

    @Test
    void aSignedDeliveryStartsABuildWithoutCredentials() {
        String account = TestAccounts.randomId();
        CodeBuildRequests root = new CodeBuildRequests(auth(account, "codebuild"));
        String name = uniqueName("hooked");
        project(root, account, name);
        ValidatableResponse created = root.call("CreateWebhook",
                "{\"projectName\":\"" + name + "\"}").statusCode(200);
        String payloadUrl = created.extract().path("webhook.payloadUrl");
        String secret = created.extract().path("webhook.secret");
        String payload = "{\"ref\":\"refs/heads/main\",\"after\":\"abc\",\"commits\":[]}";

        given().header("X-GitHub-Event", "push").header("X-Hub-Signature-256", "sha256="
                        + new LinkSigner(secret.getBytes(StandardCharsets.UTF_8)).sign(payload))
                .contentType("application/json").body(payload).urlEncodingEnabled(false)
                .post(payloadUrl.substring(payloadUrl.indexOf("/_floci/"))).then().statusCode(200)
                .body("message", equalTo("Build started"));
    }

    private String project(CodeBuildRequests codeBuild, String account, String name) {
        String arn = codeBuild.call("CreateProject", """
                {"name":"%s","source":{"type":"GITHUB_ENTERPRISE","location":"https://github.example.com/a/b.git",
                 "buildspec":"version: 0.2"},"artifacts":{"type":"NO_ARTIFACTS"},
                 "environment":{"type":"LINUX_CONTAINER","image":"alpine","computeType":"BUILD_GENERAL1_SMALL"},
                 "serviceRole":"arn:aws:iam::%s:role/missing"}""".formatted(name, account))
                .statusCode(200).extract().path("project.arn");
        cleanup.register(() -> codeBuild.call("DeleteProject", "{\"name\":\"" + name + "\"}")
                .statusCode(200));
        return arn;
    }
}
