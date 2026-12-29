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
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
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

    /** %1$s: the name of all, %2$s: the security groups, %3$s: the name the bucket's variable has. */
    private static final String CONNECTED = """
            {"Resources":{
              "Vpc":{"Type":"AWS::EC2::VPC","Properties":{"CidrBlock":"10.42.0.0/16"}},
              "Subnet":{"Type":"AWS::EC2::Subnet","Properties":{"VpcId":{"Ref":"Vpc"},"CidrBlock":"10.42.1.0/24"}},
              "One":{"Type":"AWS::EC2::SecurityGroup","Properties":{"GroupDescription":"one","VpcId":{"Ref":"Vpc"}}},
              "Two":{"Type":"AWS::EC2::SecurityGroup","Properties":{"GroupDescription":"two","VpcId":{"Ref":"Vpc"}}},
              "Connector":{"Type":"AWS::AmplifyGen3::NetworkConnector","Properties":{"NetworkConnectorName":"%1$s",
                "SubnetIds":[{"Ref":"Subnet"}],"SecurityGroupIds":[%2$s],
                "NetworkConnectorRoleArn":"arn:aws:iam::000000000000:role/operator"}},
              "Bucket":{"Type":"AWS::S3::Bucket","Properties":{"BucketName":"%1$s"}},
              "Files":{"Type":"AWS::AmplifyGen3::IntegrationConfiguration","Properties":{"IntegrationName":"%1$s",
                "IntegrationTypeId":"aws:s3:bucket",
                "ResourceConfiguration":{"S3":{"BucketArn":{"Fn::GetAtt":["Bucket","Arn"]}}},
                "EnvironmentVariables":[{"Key":"BUCKET_NAME","KeyOverride":"%3$s"}]}},
              "App":{"Type":"AWS::AmplifyGen3::App","Properties":{"AppName":"%1$s",
                "ProductionEnvironment":{"EnvironmentRoleArn":"arn:aws:iam::000000000000:role/site"},
                "PreviewEnvironment":{"EnvironmentRoleArn":"arn:aws:iam::000000000000:role/site",
                  "NetworkConfig":{"BuildNetworkConnectorArn":{"Ref":"Connector"}}}}},
              "Connection":{"Type":"AWS::AmplifyGen3::IntegrationConnection","Properties":{
                "IntegrationArn":{"Ref":"Files"},
                "EnvironmentArn":{"Fn::GetAtt":["App","PreviewEnvironment.EnvironmentArn"]}}}},
             "Outputs":{"Connection":{"Value":{"Ref":"Connection"}},
              "Integration":{"Value":{"Fn::GetAtt":["Connection","IntegrationName"]}}}}""";

    @Test
    void aStackConnectsAnEnvironmentToAVpcAndABucket() {
        String name = "cfn-gen3-" + UUID.randomUUID().toString().substring(0, 8);
        try {
            deploy("CreateStack", name, CONNECTED.formatted(name, "{\"Ref\":\"One\"}", "FILES"), "CREATE_COMPLETE");

            Map<String, String> outputs = outputs(name);
            assertEquals(name, outputs.get("Integration"));
            gen3().get("/network-connectors/" + name).then().statusCode(200).body("Status", equalTo("ACTIVE"))
                    .body("SecurityGroupIds.size()", equalTo(1)).body("UpdatedAt", nullValue());
            gen3().get("/network-connectors/" + name + "/environments").then().statusCode(200)
                    .body("ConnectorReferences.AppName", contains(name))
                    .body("ConnectorReferences[0].ConnectionTypes", contains("BUILD"));
            gen3().delete("/network-connectors/" + name).then().statusCode(409);
            gen3().get("/integration-connections/" + outputs.get("Connection")).then().statusCode(200)
                    .body("EnvironmentArn", endsWith(name + "/environment/preview"));
            gen3().get("/integration-configurations/" + name).then().statusCode(200)
                    .body("EnvironmentVariables.find { it.Key == 'BUCKET_NAME' }.KeyOverride", equalTo("FILES"));

            deploy("UpdateStack", name, CONNECTED.formatted(name, "{\"Ref\":\"One\"},{\"Ref\":\"Two\"}", "STORE"),
                    "UPDATE_COMPLETE");
            gen3().get("/network-connectors/" + name).then().statusCode(200)
                    .body("SecurityGroupIds.size()", equalTo(2)).body("UpdatedAt", notNullValue());
            gen3().get("/integration-configurations/" + name).then().statusCode(200)
                    .body("EnvironmentVariables.find { it.Key == 'BUCKET_NAME' }.KeyOverride", equalTo("STORE"));
        } finally {
            cfn("DeleteStack", name).post("/").then().statusCode(200);
            CfnStackWaits.awaitStackDeleted(name);
        }
        gen3().get("/network-connectors/" + name).then().statusCode(404)
                .body("message", equalTo("Network connector '" + name + "' not found"));
        gen3().get("/integration-configurations/" + name).then().statusCode(404);
        gen3().get("/integration-connections").then().statusCode(200)
                .body("IntegrationConnections.IntegrationName", not(hasItem(name)));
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
