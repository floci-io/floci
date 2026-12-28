package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Stack;

import java.util.List;

import static io.floci.aws.testing.CfnStackWaits.output;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/** A stack's client certificate and documentation, and the stage that uses both. */
@QuarkusTest
class ApiGatewayDocumentationCfnIntegrationTest {

    private static final String BOTH = """
            "ClientCertificateId": {"Ref": "Certificate"}, "DocumentationVersion": "1.0",""";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("apigw-documentation-cfn-it");

    @Test
    void aStackOwnsACertificateAPartAndAVersion() {
        Stack created = stack.create(template("first", "1.0", "API", BOTH, false));
        String api = output(created, "Api");
        String certificate = output(created, "Certificate");
        String part = output(created, "Part");
        assertEquals(certificate, output(created, "CertificateId"));
        assertEquals(part, output(created, "PartId"));
        assertEquals("1.0|" + api, output(created, "Version"));
        certificate(certificate).statusCode(200).body("description", equalTo("first"))
                .body("tags.team", equalTo("first"));
        stage(api).body("clientCertificateId", equalTo(certificate)).body("documentationVersion", equalTo("1.0"));

        // A failed update puts back what it changed in place.
        stack.update(template("second", "1.0", "API", BOTH, true), "UPDATE_ROLLBACK_COMPLETE");
        assertDescribed(api, certificate, part, "first");

        stack.update(template("second", "1.0", "API", BOTH, false), "UPDATE_COMPLETE");
        assertDescribed(api, certificate, part, "second");

        // Another version and another location are other resources; the stage gives up what it no longer names.
        Stack replaced = stack.update(template("second", "2.0", "MODEL", "", false), "UPDATE_COMPLETE");
        assertEquals("2.0|" + api, output(replaced, "Version"));
        assertNotEquals(part, output(replaced, "Part"));
        stage(api).body("$", not(hasKey("clientCertificateId"))).body("$", not(hasKey("documentationVersion")));
        documentation(api, "versions").body("item.version", equalTo(List.of("2.0")));
        documentation(api, "parts").body("item.id", equalTo(List.of(output(replaced, "Part"))));

        CfnStackWaits.deleteStack(stack.name());
        certificate(certificate).statusCode(404);
    }

    private static void assertDescribed(String api, String certificate, String part, String text) {
        certificate(certificate).statusCode(200).body("description", equalTo(text)).body("tags.team", equalTo(text));
        given().get("/restapis/" + api + "/documentation/versions/1.0").then().statusCode(200)
                .body("description", equalTo(text));
        given().get("/restapis/" + api + "/documentation/parts/" + part).then().statusCode(200)
                .body("properties", equalTo("{\"description\":\"" + text + "\"}"));
    }

    private static ValidatableResponse certificate(String id) {
        return given().get("/clientcertificates/" + id).then();
    }

    private static ValidatableResponse stage(String api) {
        return given().get("/restapis/" + api + "/stages/live").then().statusCode(200);
    }

    private static ValidatableResponse documentation(String api, String collection) {
        return given().get("/restapis/" + api + "/documentation/" + collection).then().statusCode(200);
    }

    private static String template(String text, String version, String partType, String stage, boolean laterFails) {
        return """
            {
              "Resources": {
                "Api": {"Type": "AWS::ApiGateway::RestApi", "Properties": {"Name": "documented"}},
                "Method": {
                  "Type": "AWS::ApiGateway::Method",
                  "Properties": {
                    "RestApiId": {"Ref": "Api"}, "ResourceId": {"Fn::GetAtt": ["Api", "RootResourceId"]},
                    "HttpMethod": "GET", "AuthorizationType": "NONE", "Integration": {"Type": "MOCK"}
                  }
                },
                "Deployment": {
                  "Type": "AWS::ApiGateway::Deployment", "DependsOn": "Method",
                  "Properties": {"RestApiId": {"Ref": "Api"}}
                },
                "Certificate": {
                  "Type": "AWS::ApiGateway::ClientCertificate",
                  "Properties": {"Description": "%1$s", "Tags": [{"Key": "team", "Value": "%1$s"}]}
                },
                "Part": {
                  "Type": "AWS::ApiGateway::DocumentationPart",
                  "Properties": {
                    "RestApiId": {"Ref": "Api"}, "Location": {"Type": "%3$s"%4$s},
                    "Properties": "{\\"description\\":\\"%1$s\\"}"
                  }
                },
                "Version": {
                  "Type": "AWS::ApiGateway::DocumentationVersion", "DependsOn": "Part",
                  "Properties": {
                    "RestApiId": {"Ref": "Api"}, "DocumentationVersion": "%2$s", "Description": "%1$s"
                  }
                },
                "Stage": {
                  "Type": "AWS::ApiGateway::Stage", "DependsOn": "Version",
                  "Properties": {
                    %5$s
                    "RestApiId": {"Ref": "Api"}, "DeploymentId": {"Ref": "Deployment"}, "StageName": "live"
                  }
                }%6$s
              },
              "Outputs": {
                "Api": {"Value": {"Ref": "Api"}},
                "Certificate": {"Value": {"Ref": "Certificate"}},
                "CertificateId": {"Value": {"Fn::GetAtt": ["Certificate", "ClientCertificateId"]}},
                "Part": {"Value": {"Ref": "Part"}},
                "PartId": {"Value": {"Fn::GetAtt": ["Part", "DocumentationPartId"]}},
                "Version": {"Value": {"Ref": "Version"}}
              }
            }
            """.formatted(text, version, partType, "MODEL".equals(partType) ? ", \"Name\": \"Pet\"" : "", stage,
                laterFails ? CfnStackWaits.failingResourceAfter("Stage") : "");
    }
}
