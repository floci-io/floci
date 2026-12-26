package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.XmlParser;
import io.floci.aws.testing.ApiGatewayRequests;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * UpdateStack keeps an AWS::ApiGateway::RestApi and the AWS::ApiGateway::Resource under it, in the
 * redeploy shape the Serverless Framework produces: only the Deployment's logical id changes. The
 * API's description and endpoint type change in place, a resource the template drops goes from the
 * kept API, and an update that fails puts the API back as it was. Its resource policy is the one the
 * template declares. An update that declares more than one endpoint type is rejected, as CreateRestApi
 * rejects it.
 */
@QuarkusTest
class ApiGatewayRestApiCfnUpdateIntegrationTest {

    private static final String API_NAME = "cfn-restapi-update";
    /** The API's description and endpoint type, and the suffix of the Deployment's logical id. */
    private static final String TEMPLATE = """
            {
              "Resources": {
                "Api": {"Type":"AWS::ApiGateway::RestApi", "Properties":{"Name":"cfn-restapi-update",
                  "Description":"%s", "EndpointConfiguration":{"Types":["%s"]}}},
                "Items": {"Type":"AWS::ApiGateway::Resource", "Properties":{
                  "RestApiId":{"Ref":"Api"},
                  "ParentId":{"Fn::GetAtt":["Api","RootResourceId"]},
                  "PathPart":"items"}},
                "Options": {"Type":"AWS::ApiGateway::Method", "Properties":{
                  "RestApiId":{"Ref":"Api"}, "ResourceId":{"Ref":"Items"},
                  "HttpMethod":"OPTIONS", "AuthorizationType":"NONE",
                  "Integration":{"Type":"MOCK"}}},
                "Deployment%s": {"Type":"AWS::ApiGateway::Deployment", "DependsOn":"Options",
                  "Properties":{"RestApiId":{"Ref":"Api"}, "StageName":"local"}}
              },
              "Outputs":{"ApiId":{"Value":{"Ref":"Api"}},
                         "ResourceId":{"Value":{"Ref":"Items"}}}
            }
            """;
    private static final String API_ONLY_TEMPLATE = """
            {
              "Resources": {
                "Api": {"Type":"AWS::ApiGateway::RestApi", "Properties":{"Name":"cfn-restapi-update",
                  "Description":"second", "EndpointConfiguration":{"Types":["EDGE"]}}}
              },
              "Outputs":{"ApiId":{"Value":{"Ref":"Api"}}}
            }
            """;
    /**
     * Further properties of the API, then any extra resources. No Method or Deployment: their
     * in-place updates have no rollback yet, so a failed update could not roll back cleanly.
     */
    private static final String API_AND_ITEMS_TEMPLATE = """
            {
              "Resources": {
                "Api": {"Type":"AWS::ApiGateway::RestApi", "Properties":{"Name":"cfn-restapi-items"%s}},
                "Items": {"Type":"AWS::ApiGateway::Resource", "Properties":{
                  "RestApiId":{"Ref":"Api"},
                  "ParentId":{"Fn::GetAtt":["Api","RootResourceId"]},
                  "PathPart":"items"}}%s
              },
              "Outputs":{"ApiId":{"Value":{"Ref":"Api"}}}
            }
            """;
    /** The API's description, then its endpoint types as a JSON list. */
    private static final String TYPES_TEMPLATE = """
            {
              "Resources": {
                "Api": {"Type":"AWS::ApiGateway::RestApi", "Properties":{"Name":"cfn-restapi-types",
                  "Description":"%s", "EndpointConfiguration":{"Types":%s}}}
              },
              "Outputs":{"ApiId":{"Value":{"Ref":"Api"}}}
            }
            """;
    /** Fails after the API has been patched: its parent does not exist. */
    private static final String FAILING_RESOURCE = """
            ,
                "Broken": {"Type":"AWS::ApiGateway::Resource", "DependsOn":"Items", "Properties":{
                  "RestApiId":{"Ref":"Api"}, "ParentId":"missing0", "PathPart":"broken"}}""";
    /** An API document whose own policy names 444455556666. */
    private static final String DOCUMENT_WITH_POLICY = """
            ,"Body":{"openapi":"3.0.1","info":{"title":"cfn-restapi-items","version":"1"},"paths":{},
              "x-amazon-apigateway-policy":%s}""".formatted(policy("444455556666"));

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void updateKeepsTheRestApiAndRemovesTheResourcesItDrops() {
        String stack = "apigw-cfn-restapi-update-it";
        try {
            stackAction(stack, "CreateStack", TEMPLATE.formatted("first", "REGIONAL", "1"));
            Map<String, String> created = outputsOnceStatusIs(stack, "CREATE_COMPLETE");

            stackAction(stack, "UpdateStack", TEMPLATE.formatted("second", "EDGE", "2"));
            Map<String, String> updated = outputsOnceStatusIs(stack, "UPDATE_COMPLETE");

            String apiId = created.get("ApiId");
            assertEquals(apiId, updated.get("ApiId"));
            assertEquals(created.get("ResourceId"), updated.get("ResourceId"));
            given().when().get("/restapis?limit=500").then().statusCode(200)
                    .body("item.findAll { it.name == '" + API_NAME + "' }.size()", equalTo(1));
            given().when().get("/restapis/" + apiId).then().statusCode(200)
                    .body("description", equalTo("second"))
                    .body("endpointConfiguration.types", contains("EDGE"));
            assertPaths(apiId, "/", "/items");

            stackAction(stack, "UpdateStack", API_ONLY_TEMPLATE);
            assertEquals(apiId, outputsOnceStatusIs(stack, "UPDATE_COMPLETE").get("ApiId"));
            assertPaths(apiId, "/");
        } finally {
            deleteStack(stack);
        }
    }

    @Test
    void theDeclaredPolicyIsTheApisUntilTheTemplateDropsIt() {
        String stack = "apigw-cfn-restapi-policy-it";
        try {
            stackAction(stack, "CreateStack", API_AND_ITEMS_TEMPLATE.formatted(declaredPolicy("111122223333"), ""));
            String apiId = outputsOnceStatusIs(stack, "CREATE_COMPLETE").get("ApiId");
            assertPolicyNames(apiId, "111122223333");

            for (String failing : List.of("", declaredPolicy("444455556666"))) {
                stackAction(stack, "UpdateStack", API_AND_ITEMS_TEMPLATE.formatted(failing, FAILING_RESOURCE));
                outputsOnceStatusIs(stack, "UPDATE_ROLLBACK_COMPLETE");
                assertPolicyNames(apiId, "111122223333");
            }

            stackAction(stack, "UpdateStack", API_AND_ITEMS_TEMPLATE.formatted("", ""));
            outputsOnceStatusIs(stack, "UPDATE_COMPLETE");
            given().when().get("/restapis/" + apiId).then().statusCode(200).body("policy", nullValue());

            given().contentType(ContentType.JSON)
                    .body(Map.of("patchOperations", List.of(Map.of("op", "replace", "path", "/policy",
                            "value", policy("444455556666")))))
                    .when().patch("/restapis/" + apiId).then().statusCode(200);
            stackAction(stack, "UpdateStack",
                    API_AND_ITEMS_TEMPLATE.formatted(",\"Description\":\"second\"", ""));
            outputsOnceStatusIs(stack, "UPDATE_COMPLETE");
            assertPolicyNames(apiId, "444455556666");
        } finally {
            deleteStack(stack);
        }
    }

    @Test
    void theDeclaredPolicyTakesThePlaceOfTheDocuments() {
        String stack = "apigw-cfn-restapi-body-policy-it";
        try {
            String apiId = createWithDocumentAndPolicy(stack);
            assertPolicyNames(apiId, "111122223333");

            stackAction(stack, "UpdateStack", API_AND_ITEMS_TEMPLATE.formatted(DOCUMENT_WITH_POLICY, ""));
            outputsOnceStatusIs(stack, "UPDATE_COMPLETE");
            assertPolicyNames(apiId, "444455556666");
        } finally {
            deleteStack(stack);
        }
    }

    @Test
    void aFailedUpdatePutsThePolicyBackThoughItsDocumentStays() {
        String stack = "apigw-cfn-restapi-body-policy-rollback-it";
        try {
            String apiId = createWithDocumentAndPolicy(stack);

            stackAction(stack, "UpdateStack", API_AND_ITEMS_TEMPLATE.formatted(DOCUMENT_WITH_POLICY, FAILING_RESOURCE));
            outputsOnceStatusIs(stack, "UPDATE_ROLLBACK_FAILED");
            assertPolicyNames(apiId, "111122223333");
        } finally {
            deleteStack(stack);
        }
    }

    @Test
    void theDeclaredSettingsAreTheApisUntilTheTemplateDropsThem() {
        String stack = "apigw-cfn-restapi-settings-" + System.nanoTime();
        try {
            stackAction(stack, "CreateStack", API_AND_ITEMS_TEMPLATE.formatted(
                    declaredSettings("[\"image/png\",\"image/gif\"]", "AUTHORIZER", 1024), ""));
            String apiId = outputsOnceStatusIs(stack, "CREATE_COMPLETE").get("ApiId");
            assertSettings(apiId, List.of("image/png", "image/gif"), "AUTHORIZER", 1024);

            for (String failing : List.of("", declaredSettings("[\"image/webp\"]", "HEADER", 0))) {
                stackAction(stack, "UpdateStack", API_AND_ITEMS_TEMPLATE.formatted(failing, FAILING_RESOURCE));
                outputsOnceStatusIs(stack, "UPDATE_ROLLBACK_COMPLETE");
                assertSettings(apiId, List.of("image/png", "image/gif"), "AUTHORIZER", 1024);
            }

            stackAction(stack, "UpdateStack", API_AND_ITEMS_TEMPLATE.formatted(
                    declaredSettings("[\"image/png\",\"*/*\"]", "HEADER", 0), ""));
            outputsOnceStatusIs(stack, "UPDATE_COMPLETE");
            assertSettings(apiId, List.of("image/png", "*/*"), "HEADER", 0);

            stackAction(stack, "UpdateStack", API_AND_ITEMS_TEMPLATE.formatted("", ""));
            outputsOnceStatusIs(stack, "UPDATE_COMPLETE");
            ApiGatewayRequests.getRestApi(apiId)
                    .body("binaryMediaTypes", nullValue())
                    .body("apiKeySource", equalTo("HEADER"))
                    .body("minimumCompressionSize", nullValue());
        } finally {
            deleteStack(stack);
        }
    }

    @Test
    void theDocumentsSettingsTakePrecedenceAndItsBinaryTypesJoinTheDeclaredOnes() {
        String stack = "apigw-cfn-restapi-body-settings-" + System.nanoTime();
        String document = """
                ,"Body":{"openapi":"3.0.1","info":{"title":"cfn-restapi-items","version":"1"},"paths":{},
                  "x-amazon-apigateway-binary-media-types":["image/gif"],
                  "x-amazon-apigateway-api-key-source":"HEADER"}""";
        try {
            stackAction(stack, "CreateStack", API_AND_ITEMS_TEMPLATE.formatted(
                    document + declaredSettings("[\"image/png\"]", "AUTHORIZER", 1024), ""));
            String apiId = outputsOnceStatusIs(stack, "CREATE_COMPLETE").get("ApiId");
            assertSettings(apiId, List.of("image/gif", "image/png"), "HEADER", 1024);
        } finally {
            deleteStack(stack);
        }
    }

    private static String declaredSettings(String binaryMediaTypes, String apiKeySource, int minimumCompressionSize) {
        return """
                ,"BinaryMediaTypes":%s,"ApiKeySourceType":"%s","MinimumCompressionSize":%d"""
                .formatted(binaryMediaTypes, apiKeySource, minimumCompressionSize);
    }

    private static void assertSettings(String apiId, List<String> binaryMediaTypes, String apiKeySource,
                                       int minimumCompressionSize) {
        ApiGatewayRequests.getRestApi(apiId)
                .body("binaryMediaTypes", containsInAnyOrder(binaryMediaTypes.toArray()))
                .body("apiKeySource", equalTo(apiKeySource))
                .body("minimumCompressionSize", equalTo(minimumCompressionSize));
    }

    private static String describedAs(String description, String endpointType) {
        return ",\"Description\":\"" + description
                + "\",\"EndpointConfiguration\":{\"Types\":[\"" + endpointType + "\"]}";
    }

    /** Creates the stack with {@link #DOCUMENT_WITH_POLICY} and a declared policy that names 111122223333; returns the API's ID. */
    private static String createWithDocumentAndPolicy(String stack) {
        stackAction(stack, "CreateStack",
                API_AND_ITEMS_TEMPLATE.formatted(DOCUMENT_WITH_POLICY + declaredPolicy("111122223333"), ""));
        return outputsOnceStatusIs(stack, "CREATE_COMPLETE").get("ApiId");
    }

    private static String declaredPolicy(String deniedAccount) {
        return ",\"Policy\":" + policy(deniedAccount);
    }

    private static String policy(String deniedAccount) {
        return """
                {"Version":"2012-10-17","Statement":[{"Effect":"Deny","Action":"execute-api:Invoke",\
                "Principal":{"AWS":"%s"},"Resource":"execute-api:/*"}]}""".formatted(deniedAccount);
    }

    private static void assertPolicyNames(String apiId, String account) {
        given().when().get("/restapis/" + apiId).then().statusCode(200).body("policy", containsString(account));
    }

    @Test
    void failedUpdatePutsTheRestApiBack() {
        String stack = "apigw-cfn-restapi-rollback-it";
        try {
            stackAction(stack, "CreateStack",
                    API_AND_ITEMS_TEMPLATE.formatted(describedAs("first", "REGIONAL"), ""));
            String apiId = outputsOnceStatusIs(stack, "CREATE_COMPLETE").get("ApiId");

            stackAction(stack, "UpdateStack",
                    API_AND_ITEMS_TEMPLATE.formatted(describedAs("second", "EDGE"), FAILING_RESOURCE));
            assertEquals(apiId, outputsOnceStatusIs(stack, "UPDATE_ROLLBACK_COMPLETE").get("ApiId"));

            given().when().get("/restapis/" + apiId).then().statusCode(200)
                    .body("description", equalTo("first"))
                    .body("endpointConfiguration.types", contains("REGIONAL"));
            assertPaths(apiId, "/", "/items");
        } finally {
            deleteStack(stack);
        }
    }

    @Test
    void updateWithMoreThanOneEndpointTypeIsRejected() {
        String stack = "apigw-cfn-restapi-types-it";
        try {
            stackAction(stack, "CreateStack", TYPES_TEMPLATE.formatted("first", "[\"REGIONAL\"]"));
            String apiId = outputsOnceStatusIs(stack, "CREATE_COMPLETE").get("ApiId");

            // CreateRestApi rejects more than one type, so an update does too.
            stackAction(stack, "UpdateStack", TYPES_TEMPLATE.formatted("second", "[\"REGIONAL\", \"EDGE\"]"));
            assertEquals(apiId, outputsOnceStatusIs(stack, "UPDATE_ROLLBACK_COMPLETE").get("ApiId"));

            given().when().get("/restapis/" + apiId).then().statusCode(200)
                    .body("description", equalTo("first"))
                    .body("endpointConfiguration.types", contains("REGIONAL"));
        } finally {
            deleteStack(stack);
        }
    }

    private static void assertPaths(String apiId, String... paths) {
        given().when().get("/restapis/" + apiId + "/resources").then().statusCode(200)
                .body("item.path", containsInAnyOrder(paths));
    }

    private static void stackAction(String stack, String action, String template) {
        given().contentType("application/x-www-form-urlencoded")
                .formParam("Action", action)
                .formParam("StackName", stack)
                .formParam("TemplateBody", template)
                .when().post("/").then().statusCode(200);
    }

    private static Map<String, String> outputsOnceStatusIs(String stack, String status) {
        CfnStackWaits.StackState state = CfnStackWaits.awaitTerminal(stack);
        assertEquals(status, state.status(), state.reason());
        String xml = given().contentType("application/x-www-form-urlencoded")
                .formParam("Action", "DescribeStacks")
                .formParam("StackName", stack)
                .when().post("/").then().statusCode(200)
                .extract().asString();
        return XmlParser.extractPairs(xml, "Outputs", "OutputKey", "OutputValue");
    }

    private static void deleteStack(String stack) {
        given().contentType("application/x-www-form-urlencoded")
                .formParam("Action", "DeleteStack")
                .formParam("StackName", stack)
                .when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStackDeleted(stack);
    }
}
