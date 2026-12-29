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
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** The {@code AWS::AmplifyGen3} types through real stack operations, read back through Gen 3's API. */
@QuarkusTest
class CloudFormationAmplifyGen3IntegrationTest {

    /** %1$s: the app's name, %2$s: the preset of the custom environment, %3$s: the name of a variable. */
    private static final String TEMPLATE = """
            {"Resources":{
              "App":{"Type":"AWS::AmplifyGen3::App","Properties":{"AppName":"%1$s",
                "ProductionEnvironment":{"EnvironmentRoleArn":"arn:aws:iam::000000000000:role/site"},
                "PreviewEnvironment":{"EnvironmentRoleArn":"arn:aws:iam::000000000000:role/site"}}},
              "Qa":{"Type":"AWS::AmplifyGen3::Environment","DependsOn":"App","Properties":{"AppName":"%1$s",
                "EnvironmentName":"qa","EnvironmentRoleArn":"arn:aws:iam::000000000000:role/site",
                "GradualRolloutConfig":{"PresetConfig":{"Preset":"%2$s"}},
                "EnvironmentVariables":[{"Key":"%3$s","Value":"1","Type":"PLAINTEXT"}]}},
              "Domain":{"Type":"AWS::AmplifyGen3::DomainAssociation","DependsOn":"App","Properties":{
                "AppName":"%1$s","DomainName":"www.%1$s.test","DnsManagementType":"MANUAL",
                "Routing":{"Redirect":{"TargetUrl":"https://%1$s.test","StatusCode":"HTTP_301"}}}}},
             "Outputs":{
              "AppRef":{"Value":{"Ref":"App"}},"AppArn":{"Value":{"Fn::GetAtt":["App","AppArn"]}},
              "ProductionArn":{"Value":{"Fn::GetAtt":["App","ProductionEnvironment.EnvironmentArn"]}},
              "QaRef":{"Value":{"Ref":"Qa"}},"QaArn":{"Value":{"Fn::GetAtt":["Qa","EnvironmentArn"]}},
              "DomainRef":{"Value":{"Ref":"Domain"}},
              "QaType":{"Value":{"Fn::GetAtt":["Qa","Type"]}}}}""";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aStackMakesUpdatesRollsBackAndDeletesItsEntities() {
        String name = "cfn-gen3-" + UUID.randomUUID().toString().substring(0, 8);
        String qa = "/apps/" + name + "/environments/qa";
        try {
            deploy("CreateStack", name, TEMPLATE.formatted(name, "ALL_AT_ONCE", "A"), "CREATE_COMPLETE");

            Map<String, String> outputs = outputs(name);
            String arn = gen3().get("/apps/" + name).then().statusCode(200).extract().path("AppArn");
            assertEquals(Map.of("AppRef", arn, "AppArn", arn, "ProductionArn", arn + "/environment/production",
                    "QaRef", arn + "/environment/qa", "QaArn", arn + "/environment/qa", "QaType", "CUSTOM",
                    "DomainRef", arn + "/domain/www." + name + ".test"), outputs);
            gen3().get("/apps/" + name + "/domains/www." + name + ".test").then().statusCode(200)
                    .body("Routing.redirect.StatusCode", equalTo("HTTP_301"));

            deploy("UpdateStack", name, TEMPLATE.formatted(name, "CANARY_10_PERCENT_5_MINUTES", "B"),
                    "UPDATE_COMPLETE");
            gen3().get(qa).then().statusCode(200)
                    .body("GradualRolloutConfig.PresetConfig.Preset", equalTo("CANARY_10_PERCENT_5_MINUTES"));
            gen3().get(qa + "/environment-variables").then().statusCode(200)
                    .body("EnvironmentVariables.Key", contains("B"));

            // The runtime reserves the name, so the update fails after it changed the rollout.
            deploy("UpdateStack", name, TEMPLATE.formatted(name, "ALL_AT_ONCE", "AWS_REGION"),
                    "UPDATE_ROLLBACK_COMPLETE");
            gen3().get(qa).then().statusCode(200)
                    .body("GradualRolloutConfig.PresetConfig.Preset", equalTo("CANARY_10_PERCENT_5_MINUTES"));
        } finally {
            cfn("DeleteStack", name).post("/").then().statusCode(200);
            CfnStackWaits.awaitStackDeleted(name);
        }
        gen3().get("/apps/" + name).then().statusCode(404);
    }

    private static RequestSpecification gen3() {
        return given().header("Authorization", auth("000000000000", "amplifygen3"));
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
