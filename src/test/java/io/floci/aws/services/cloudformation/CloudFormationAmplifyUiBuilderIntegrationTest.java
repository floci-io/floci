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
import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** The {@code AWS::AmplifyUIBuilder} types through real stack operations, read back through UI Builder's API. */
@QuarkusTest
class CloudFormationAmplifyUiBuilderIntegrationTest {

    /** %1$s: the theme's font, %2$s: the name of the form. */
    private static final String TEMPLATE = """
            {"Resources":{
              "App":{"Type":"AWS::Amplify::App","Properties":{"Name":"studio"}},
              "Theme":{"Type":"AWS::AmplifyUIBuilder::Theme","Properties":{
                "AppId":{"Fn::GetAtt":["App","AppId"]},"EnvironmentName":"staging","Name":"Dark",
                "Values":[{"Key":"font","Value":{"Value":"%1$s"}}]}},
              "Form":{"Type":"AWS::AmplifyUIBuilder::Form","DependsOn":"Theme","Properties":{
                "AppId":{"Fn::GetAtt":["App","AppId"]},"EnvironmentName":"staging","Name":"%2$s",
                "DataType":{"DataSourceType":"DataStore","DataTypeName":"Post"},"FormActionType":"create",
                "SchemaVersion":"1.0","Fields":{"title":{"Label":"Title"}},"Style":{},"SectionalElements":{}}}},
             "Outputs":{
              "AppId":{"Value":{"Fn::GetAtt":["App","AppId"]}},
              "ThemeRef":{"Value":{"Ref":"Theme"}},"ThemeId":{"Value":{"Fn::GetAtt":["Theme","Id"]}},
              "ThemeCreatedAt":{"Value":{"Fn::GetAtt":["Theme","CreatedAt"]}}}}""";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aStackMakesUpdatesRollsBackAndDeletesItsEntities() {
        String stack = "cfn-uibuilder-" + UUID.randomUUID().toString().substring(0, 8);
        String environment;
        try {
            deploy("CreateStack", stack, TEMPLATE.formatted("Inter", "Contact"), "CREATE_COMPLETE");

            Map<String, String> outputs = outputs(stack);
            assertEquals(outputs.get("AppId") + "|staging|" + outputs.get("ThemeId"), outputs.get("ThemeRef"));
            environment = "/app/" + outputs.get("AppId") + "/environment/staging";
            String theme = environment + "/themes/" + outputs.get("ThemeId");
            uiBuilder().get(theme).then().statusCode(200).body("createdAt", equalTo(outputs.get("ThemeCreatedAt")))
                    .body("values[0].value.value", equalTo("Inter"));
            uiBuilder().get(environment + "/forms").then().statusCode(200).body("entities[0].name", equalTo("Contact"));

            deploy("UpdateStack", stack, TEMPLATE.formatted("Arial", "contact"), "UPDATE_ROLLBACK_COMPLETE");
            uiBuilder().get(theme).then().statusCode(200).body("values[0].value.value", equalTo("Inter"));
        } finally {
            cfn("DeleteStack", stack).post("/").then().statusCode(200);
            CfnStackWaits.awaitStackDeleted(stack);
        }
        uiBuilder().get(environment + "/themes").then().statusCode(200).body("entities", hasSize(0));
        uiBuilder().get(environment + "/forms").then().statusCode(200).body("entities", hasSize(0));
    }

    private static RequestSpecification uiBuilder() {
        return given().header("Authorization", auth("000000000000", "amplifyuibuilder"));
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
