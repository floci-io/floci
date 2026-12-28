package io.floci.aws.services.cloudformation;

import io.floci.aws.services.codebuild.CodeBuildRequests;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Stack;

import java.util.List;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/** A stack's source credential, and the webhook and visibility its project asks for. */
@QuarkusTest
class CodeBuildWebhookCfnIntegrationTest {

    private static final CodeBuildRequests CODE_BUILD = CodeBuildRequests.of("000000000000");
    private static final String PUBLIC = "\"Visibility\": \"PUBLIC_READ\",";
    private static final String TRIGGERS = """
            "Triggers": {"Webhook": true, "FilterGroups": [[{"Type": "EVENT", "Pattern": "%s"}]]},""";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("codebuild-webhook-cfn-it");

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aStackGivesItsProjectAWebhookAndTakesItAway() {
        Stack created = stack.create(template("SECRETS_MANAGER", PUBLIC + TRIGGERS.formatted("PUSH"), false));
        String credential = output(created, "Credential");
        assertEquals(credential, output(created, "CredentialArn"));
        credentials().body("sourceCredentialsInfos.arn", hasItem(credential));
        String payloadUrl = project()
                .body("projects[0].projectVisibility", equalTo("PUBLIC_READ"))
                .body("projects[0].webhook.filterGroups[0][0].pattern", equalTo("PUSH"))
                .extract().path("projects[0].webhook.payloadUrl");

        stack.update(template("SECRETS_MANAGER", PUBLIC + TRIGGERS.formatted("RELEASED"), false), "UPDATE_COMPLETE");
        project().body("projects[0].webhook.filterGroups[0][0].pattern", equalTo("RELEASED"))
                .body("projects[0].webhook.payloadUrl", equalTo(payloadUrl));

        stack.update(template("SECRETS_MANAGER", PUBLIC + "\"Triggers\": {\"Webhook\": true},", false),
                "UPDATE_COMPLETE");
        project().body("projects[0].webhook.filterGroups", equalTo(List.of()))
                .body("projects[0].webhook.payloadUrl", equalTo(payloadUrl));

        // Another way to authenticate is another credential, which a rolled back update takes away again. The project
        // stays as it is: Floci does not roll back a change to one.
        stack.update(template("CODECONNECTIONS", PUBLIC + "\"Triggers\": {\"Webhook\": true},", true),
                "UPDATE_ROLLBACK_COMPLETE");
        credentials().body("sourceCredentialsInfos.findAll { it.serverType == 'GITLAB' }.arn",
                equalTo(List.of(credential)));

        Stack replaced = stack.update(template("CODECONNECTIONS", "", false), "UPDATE_COMPLETE");
        String replacement = output(replaced, "Credential");
        assertNotEquals(credential, replacement);
        credentials().body("sourceCredentialsInfos.findAll { it.serverType == 'GITLAB' }.arn",
                equalTo(List.of(replacement)));
        project().body("projects[0]", not(hasKey("webhook")))
                .body("projects[0].projectVisibility", equalTo("PRIVATE"));

        CfnStackWaits.deleteStack(stack.name());

        credentials().body("sourceCredentialsInfos.arn", not(hasItem(replacement)));
        project().body("projectsNotFound", equalTo(List.of(stack.name())));
    }

    @Test
    void anUpdateTakesOverNoCredentialImportedOutsideTheStack() {
        stack.create(template("SECRETS_MANAGER", "", false));
        String outside = CODE_BUILD.call("ImportSourceCredentials", """
                {"serverType":"GITLAB","authType":"CODECONNECTIONS","token":"outside"}""").statusCode(200)
                .extract().path("arn");
        try {
            stack.update(template("CODECONNECTIONS", "", false), "UPDATE_ROLLBACK_COMPLETE");
            CfnStackWaits.deleteStack(stack.name());
            credentials().body("sourceCredentialsInfos.arn", hasItem(outside));
        } finally {
            CODE_BUILD.call("DeleteSourceCredentials", "{\"arn\":\"" + outside + "\"}");
        }
    }

    private String template(String authType, String properties, boolean laterFails) {
        return """
            {
              "Resources": {
                "Credential": {
                  "Type": "AWS::CodeBuild::SourceCredential",
                  "Properties": {"ServerType": "GITLAB", "AuthType": "%s", "Token": "placeholder"}
                },
                "Project": {
                  "Type": "AWS::CodeBuild::Project",
                  "DependsOn": "Credential",
                  "Properties": {
                    "Name": "%s",
                    %s
                    "ServiceRole": "arn:aws:iam::000000000000:role/builds",
                    "Source": {"Type": "GITLAB", "Location": "https://gitlab.com/acme/demo.git"},
                    "Artifacts": {"Type": "NO_ARTIFACTS"},
                    "Environment": {"Type": "LINUX_CONTAINER", "Image": "alpine",
                                    "ComputeType": "BUILD_GENERAL1_SMALL"}
                  }
                }%s
              },
              "Outputs": {
                "Credential": {"Value": {"Ref": "Credential"}},
                "CredentialArn": {"Value": {"Fn::GetAtt": ["Credential", "Arn"]}}
              }
            }
            """.formatted(authType, stack.name(), properties,
                laterFails ? CfnStackWaits.failingResourceAfter("Project") : "");
    }

    private ValidatableResponse project() {
        return CODE_BUILD.call("BatchGetProjects", "{\"names\":[\"" + stack.name() + "\"]}").statusCode(200);
    }

    private static ValidatableResponse credentials() {
        return CODE_BUILD.call("ListSourceCredentials", "{}").statusCode(200);
    }
}
