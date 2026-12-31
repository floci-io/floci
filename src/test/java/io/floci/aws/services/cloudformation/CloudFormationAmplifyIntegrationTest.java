package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.XmlParser;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.CfnRequests.cfn;
import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** The four {@code AWS::Amplify} types through real stack operations, read back through Amplify's API. */
@QuarkusTest
class CloudFormationAmplifyIntegrationTest {

    /** %1$s: the description, %2$s: the subdomain, %3$s: another resource. */
    private static final String TEMPLATE = """
            {"Resources":{
              "App":{"Type":"AWS::Amplify::App","Properties":{"Name":"shop","Description":"%1$s"}},
              "Main":{"Type":"AWS::Amplify::Branch","Properties":{"AppId":{"Fn::GetAtt":["App","AppId"]},
                "BranchName":"main","EnvironmentVariables":[{"Name":"STAGE","Value":"beta"}]}},
              "Site":{"Type":"AWS::Amplify::Domain","DependsOn":"Main","Properties":{
                "AppId":{"Fn::GetAtt":["App","AppId"]},"DomainName":"cfn-amplify.test",
                "SubDomainSettings":[{"Prefix":"%2$s","BranchName":"main"}]}},
              "Hook":{"Type":"AWS::Amplify::Webhook","DependsOn":"Main","Properties":{
                "AppId":{"Fn::GetAtt":["App","AppId"]},"BranchName":"main"}}%3$s},
             "Outputs":{
              "AppRef":{"Value":{"Ref":"App"}},"AppArn":{"Value":{"Fn::GetAtt":["App","Arn"]}},
              "AppId":{"Value":{"Fn::GetAtt":["App","AppId"]}},"AppName":{"Value":{"Fn::GetAtt":["App","AppName"]}},
              "AppDomain":{"Value":{"Fn::GetAtt":["App","DefaultDomain"]}},
              "MainRef":{"Value":{"Ref":"Main"}},"MainArn":{"Value":{"Fn::GetAtt":["Main","Arn"]}},
              "SiteRef":{"Value":{"Ref":"Site"}},"SiteArn":{"Value":{"Fn::GetAtt":["Site","Arn"]}},
              "SiteStatus":{"Value":{"Fn::GetAtt":["Site","StatusReason"]}},
              "SiteRecord":{"Value":{"Fn::GetAtt":["Site","CertificateRecord"]}},
              "HookRef":{"Value":{"Ref":"Hook"}},"HookArn":{"Value":{"Fn::GetAtt":["Hook","Arn"]}},
              "HookId":{"Value":{"Fn::GetAtt":["Hook","WebhookId"]}},
              "HookUrl":{"Value":{"Fn::GetAtt":["Hook","WebhookUrl"]}}}}""";
    /** A branch of an app that does not exist, made after everything else. */
    private static final String FAILS = """
            ,"Broken":{"Type":"AWS::Amplify::Branch","DependsOn":["App","Site"],
              "Properties":{"AppId":"d123456789","BranchName":"main"}}""";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aStackMakesUpdatesRollsBackAndDeletesTheFourTypes() {
        String stack = "cfn-amplify-" + UUID.randomUUID().toString().substring(0, 8);
        Map<String, String> outputs;
        String app;
        try {
            deploy("CreateStack", stack, TEMPLATE.formatted("one", "www", ""), "CREATE_COMPLETE");

            outputs = outputs(stack);
            app = "/apps/" + outputs.get("AppId");
            for (String resource : new String[] {"App", "Main", "Site", "Hook"}) {
                assertEquals(outputs.get(resource + "Ref"), outputs.get(resource + "Arn"), resource);
            }
            amplify().get(app).then().statusCode(200).body("app.appArn", equalTo(outputs.get("AppRef")))
                    .body("app.name", equalTo(outputs.get("AppName")))
                    .body("app.defaultDomain", equalTo(outputs.get("AppDomain")));
            amplify().get(app + "/branches/main").then().statusCode(200)
                    .body("branch.branchArn", equalTo(outputs.get("MainRef")))
                    .body("branch.environmentVariables.STAGE", equalTo("beta"));
            amplify().get(app + "/domains/cfn-amplify.test").then().statusCode(200)
                    .body("domainAssociation.domainAssociationArn", equalTo(outputs.get("SiteRef")))
                    .body("domainAssociation.certificateVerificationDNSRecord", equalTo(outputs.get("SiteRecord")));
            assertEquals("No reason found", outputs.get("SiteStatus"));
            amplify().get("/webhooks/" + outputs.get("HookId")).then().statusCode(200)
                    .body("webhook.webhookArn", equalTo(outputs.get("HookRef")))
                    .body("webhook.webhookUrl", equalTo(outputs.get("HookUrl")));

            deploy("UpdateStack", stack, TEMPLATE.formatted("two", "shop", ""), "UPDATE_COMPLETE");
            assertState(app, "two", "shop");

            deploy("UpdateStack", stack, TEMPLATE.formatted("three", "blog", FAILS), "UPDATE_ROLLBACK_COMPLETE");
            assertState(app, "two", "shop");
        } finally {
            cfn("DeleteStack", stack).post("/").then().statusCode(200);
            CfnStackWaits.awaitStackDeleted(stack);
        }
        amplify().get(app).then().statusCode(404);
        amplify().get("/webhooks/" + outputs.get("HookId")).then().statusCode(404);
    }

    private static RequestSpecification amplify() {
        return given().header("Authorization", auth("000000000000", "amplify"));
    }

    private static void assertState(String app, String description, String subDomain) {
        amplify().get(app).then().statusCode(200).body("app.description", equalTo(description));
        amplify().get(app + "/domains/cfn-amplify.test").then().statusCode(200)
                .body("domainAssociation.subDomains[0].subDomainSetting.prefix", equalTo(subDomain));
    }

    private static void deploy(String action, String stack, String template, String expected) {
        cfn(action, stack).formParam("TemplateBody", template).post("/").then().statusCode(200);
        CfnStackWaits.StackState state = CfnStackWaits.awaitTerminal(stack);
        assertEquals(expected, state.status(), state.reason());
    }

    private static Map<String, String> outputs(String stack) {
        String body = cfn("DescribeStacks", stack).post("/").then().statusCode(200).extract().asString();
        return XmlParser.extractPairs(body, "Outputs", "OutputKey", "OutputValue");
    }
}
