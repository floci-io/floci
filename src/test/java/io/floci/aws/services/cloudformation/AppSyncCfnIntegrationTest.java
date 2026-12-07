package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.XmlParser;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.SidecarContainersProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;

import static io.floci.aws.testing.CfnRequests.cfn;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Deploys the AppSync shape a Serverless Framework {@code appSync:} block compiles to: an API with
 * inline schema, a DynamoDB and a relational data source, an {@code APPSYNC_JS} pipeline function
 * and the PIPELINE resolver that calls it, plus an API key, and asserts the control plane really
 * holds them.
 *
 * <p>The point of going through a stack rather than the provisioner alone is the ordering: the data
 * sources and resolvers are created behind the schema, whose compilation is asynchronous and locks
 * the API while it runs. It also pins the two {@code Fn::GetAtt} attributes such a template is
 * built on, {@code GraphQlApi.ApiId} and {@code FunctionConfiguration.FunctionId}: an unset
 * attribute resolves to the literal string {@code "LogicalId.Attr"} and every dependent resource
 * would then be wired to that text instead of an id.
 *
 * <p>Runs against the real GraphQL sidecar image, started by {@code GraphqlSidecarManager}: the
 * schema deploy above needs it, and the shared profile namespaces the container so a local run
 * never touches a developer's own running sidecar, and skips (rather than fails) without Docker.
 */
@QuarkusTest
@TestProfile(SidecarContainersProfile.class)
class AppSyncCfnIntegrationTest {

    @BeforeAll
    static void requireDockerAndTheSidecarImage() {
        SidecarContainersProfile.requireDockerAndImage("floci.services.appsync.graphql-image");
    }

    private static final String CFN_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260905/us-east-1/cloudformation/aws4_request";
    private static final String APPSYNC_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260905/us-east-1/appsync/aws4_request";
    private static final String STACK = "appsync-cfn-it";
    private static final String REMOVAL_STACK = "appsync-cfn-removal-it";
    private static final String ROLLBACK_STACK = "appsync-cfn-rollback-it";

    private static final String TEMPLATE = """
        {
          "Parameters": {"FieldLogLevel": {"Type": "String"}},
          "Resources": {
            "GraphQlApi": {
              "Type": "AWS::AppSync::GraphQLApi",
              "Properties": {
                "Name": "appsync-cfn-it-api",
                "AuthenticationType": "API_KEY",
                "XrayEnabled": false,
                "EnvironmentVariables": {"STRIPE_PRODUCT_SMALL_ID": "prod_small"},
                "LogConfig": {"FieldLogLevel": {"Ref": "FieldLogLevel"}}
              }
            },
            "GraphQlSchema": {
              "Type": "AWS::AppSync::GraphQLSchema",
              "Properties": {
                "ApiId": {"Fn::GetAtt": ["GraphQlApi", "ApiId"]},
                "Definition": "type Message { id: ID! } type Query { getMessages: [Message] }"
              }
            },
            "GraphQlDsAuthKeys": {
              "Type": "AWS::AppSync::DataSource",
              "DependsOn": "GraphQlSchema",
              "Properties": {
                "ApiId": {"Fn::GetAtt": ["GraphQlApi", "ApiId"]},
                "Name": "publicApiAuthKeysTable",
                "Type": "AMAZON_DYNAMODB",
                "DynamoDBConfig": {
                  "AwsRegion": {"Ref": "AWS::Region"},
                  "TableName": "appsync-cfn-it-auth-keys",
                  "UseCallerCredentials": false
                }
              }
            },
            "GraphQlDsAccountDb": {
              "Type": "AWS::AppSync::DataSource",
              "DependsOn": "GraphQlSchema",
              "Properties": {
                "ApiId": {"Fn::GetAtt": ["GraphQlApi", "ApiId"]},
                "Name": "accountDB",
                "Type": "RELATIONAL_DATABASE",
                "RelationalDatabaseConfig": {
                  "RelationalDatabaseSourceType": "RDS_HTTP_ENDPOINT",
                  "RdsHttpEndpointConfig": {
                    "AwsRegion": {"Ref": "AWS::Region"},
                    "DbClusterIdentifier": "appsync-cfn-it-cluster",
                    "DatabaseName": "accountdb",
                    "AwsSecretStoreArn": "arn:aws:secretsmanager:us-east-1:000000000000:secret:db"
                  }
                }
              }
            },
            "GraphQlFnGetMessages": {
              "Type": "AWS::AppSync::FunctionConfiguration",
              "Properties": {
                "ApiId": {"Fn::GetAtt": ["GraphQlApi", "ApiId"]},
                "Name": "Query_getMessages_0",
                "DataSourceName": {"Fn::GetAtt": ["GraphQlDsAccountDb", "Name"]},
                "FunctionVersion": "2018-05-29",
                "Runtime": {"Name": "APPSYNC_JS", "RuntimeVersion": "1.0.0"},
                "Code": "export function request(ctx) { return {}; }"
              }
            },
            "GraphQlResolverQuerygetMessages": {
              "Type": "AWS::AppSync::Resolver",
              "Properties": {
                "ApiId": {"Fn::GetAtt": ["GraphQlApi", "ApiId"]},
                "TypeName": "Query",
                "FieldName": "getMessages",
                "Kind": "PIPELINE",
                "Runtime": {"Name": "APPSYNC_JS", "RuntimeVersion": "1.0.0"},
                "Code": "export function response(ctx) { return ctx.prev.result; }",
                "PipelineConfig": {
                  "Functions": [{"Fn::GetAtt": ["GraphQlFnGetMessages", "FunctionId"]}]
                }
              }
            },
            "GraphQlApiKey": {
              "Type": "AWS::AppSync::ApiKey",
              "Properties": {
                "ApiId": {"Fn::GetAtt": ["GraphQlApi", "ApiId"]},
                "Description": "integration"
              }
            }
          },
          "Outputs": {
            "ApiId": {"Value": {"Fn::GetAtt": ["GraphQlApi", "ApiId"]}},
            "ApiRef": {"Value": {"Ref": "GraphQlApi"}},
            "ApiArn": {"Value": {"Fn::GetAtt": ["GraphQlApi", "Arn"]}},
            "GraphQLUrl": {"Value": {"Fn::GetAtt": ["GraphQlApi", "GraphQLUrl"]}},
            "DataSourceName": {"Value": {"Fn::GetAtt": ["GraphQlDsAccountDb", "Name"]}},
            "FunctionId": {"Value": {"Fn::GetAtt": ["GraphQlFnGetMessages", "FunctionId"]}},
            "ApiKey": {"Value": {"Fn::GetAtt": ["GraphQlApiKey", "ApiKey"]}},
            "ApiKeyRef": {"Value": {"Ref": "GraphQlApiKey"}},
            "ApiKeyArn": {"Value": {"Fn::GetAtt": ["GraphQlApiKey", "Arn"]}}
          }
        }
        """;

    private static final String REMOVAL_FIRST = """
        {
          "Conditions": {"Off": {"Fn::Equals": ["a", "b"]}},
          "Resources": {
            "GraphQlApi": {
              "Type": "AWS::AppSync::GraphQLApi",
              "Properties": {
                "Name": "appsync-cfn-removal-it-api",
                "AuthenticationType": "API_KEY",
                "OwnerContact": "platform-team",
                "IntrospectionConfig": {"Fn::If": ["Off", "DISABLED", {"Ref": "AWS::NoValue"}]}
              }
            }
          },
          "Outputs": {"ApiId": {"Value": {"Fn::GetAtt": ["GraphQlApi", "ApiId"]}}}
        }
        """;

    private static final String REMOVAL_SECOND = """
        {
          "Resources": {
            "GraphQlApi": {
              "Type": "AWS::AppSync::GraphQLApi",
              "Properties": {
                "Name": "appsync-cfn-removal-it-api",
                "AuthenticationType": "API_KEY"
              }
            }
          },
          "Outputs": {"ApiId": {"Value": {"Fn::GetAtt": ["GraphQlApi", "ApiId"]}}}
        }
        """;

    private static final String ROLLBACK_FIRST = """
        {
          "Resources": {
            "GraphQlApi": {
              "Type": "AWS::AppSync::GraphQLApi",
              "Properties": {
                "Name": "appsync-cfn-rollback-it-api",
                "AuthenticationType": "API_KEY",
                "OwnerContact": "platform-team",
                "QueryDepthLimit": 10
              }
            },
            "GraphQlDs": {
              "Type": "AWS::AppSync::DataSource",
              "Properties": {
                "ApiId": {"Fn::GetAtt": ["GraphQlApi", "ApiId"]},
                "Name": "rollbackDs",
                "Type": "NONE",
                "Description": "first",
                "ServiceRoleArn": "arn:aws:iam::000000000000:role/rollback-it"
              }
            },
            "GraphQlFn": {
              "Type": "AWS::AppSync::FunctionConfiguration",
              "Properties": {
                "ApiId": {"Fn::GetAtt": ["GraphQlApi", "ApiId"]},
                "Name": "rollbackFn",
                "DataSourceName": {"Fn::GetAtt": ["GraphQlDs", "Name"]},
                "FunctionVersion": "2018-05-29",
                "RequestMappingTemplate": "first request",
                "ResponseMappingTemplate": "first response"
              }
            },
            "GraphQlResolver": {
              "Type": "AWS::AppSync::Resolver",
              "Properties": {
                "ApiId": {"Fn::GetAtt": ["GraphQlApi", "ApiId"]},
                "TypeName": "Query",
                "FieldName": "getMessages",
                "DataSourceName": {"Fn::GetAtt": ["GraphQlDs", "Name"]},
                "RequestMappingTemplate": "first request",
                "ResponseMappingTemplate": "first response"
              }
            },
            "GraphQlApiKey": {
              "Type": "AWS::AppSync::ApiKey",
              "Properties": {
                "ApiId": {"Fn::GetAtt": ["GraphQlApi", "ApiId"]},
                "Description": "first"
              }
            }
          },
          "Outputs": {
            "ApiId": {"Value": {"Fn::GetAtt": ["GraphQlApi", "ApiId"]}},
            "FunctionId": {"Value": {"Fn::GetAtt": ["GraphQlFn", "FunctionId"]}}
          }
        }
        """;

    /**
     * Changes one member and drops another on every type, adds a data source, then fails on a
     * resolver that names resolver code in S3, which the provisioner refuses. {@code %d} is the
     * API key's new expiry.
     */
    private static final String ROLLBACK_SECOND = """
        {
          "Resources": {
            "GraphQlApi": {
              "Type": "AWS::AppSync::GraphQLApi",
              "Properties": {
                "Name": "appsync-cfn-rollback-it-api",
                "AuthenticationType": "API_KEY",
                "QueryDepthLimit": 20
              }
            },
            "GraphQlDs": {
              "Type": "AWS::AppSync::DataSource",
              "Properties": {
                "ApiId": {"Fn::GetAtt": ["GraphQlApi", "ApiId"]},
                "Name": "rollbackDs",
                "Type": "NONE",
                "Description": "second"
              }
            },
            "GraphQlFn": {
              "Type": "AWS::AppSync::FunctionConfiguration",
              "Properties": {
                "ApiId": {"Fn::GetAtt": ["GraphQlApi", "ApiId"]},
                "Name": "rollbackFn",
                "DataSourceName": {"Fn::GetAtt": ["GraphQlDs", "Name"]},
                "FunctionVersion": "2018-05-29",
                "RequestMappingTemplate": "second request"
              }
            },
            "GraphQlResolver": {
              "Type": "AWS::AppSync::Resolver",
              "Properties": {
                "ApiId": {"Fn::GetAtt": ["GraphQlApi", "ApiId"]},
                "TypeName": "Query",
                "FieldName": "getMessages",
                "DataSourceName": {"Fn::GetAtt": ["GraphQlDs", "Name"]},
                "RequestMappingTemplate": "second request"
              }
            },
            "GraphQlApiKey": {
              "Type": "AWS::AppSync::ApiKey",
              "Properties": {
                "ApiId": {"Fn::GetAtt": ["GraphQlApi", "ApiId"]},
                "Expires": %d
              }
            },
            "GraphQlDsCreated": {
              "Type": "AWS::AppSync::DataSource",
              "Properties": {
                "ApiId": {"Fn::GetAtt": ["GraphQlApi", "ApiId"]},
                "Name": "createdByTheUpdate",
                "Type": "NONE"
              }
            },
            "GraphQlResolverLater": {
              "Type": "AWS::AppSync::Resolver",
              "DependsOn": ["GraphQlResolver", "GraphQlApiKey", "GraphQlDsCreated"],
              "Properties": {
                "ApiId": {"Fn::GetAtt": ["GraphQlApi", "ApiId"]},
                "TypeName": "Query",
                "FieldName": "later",
                "DataSourceName": {"Fn::GetAtt": ["GraphQlDs", "Name"]},
                "CodeS3Location": "s3://rollback-it/resolver.js"
              }
            }
          }
        }
        """;

    @Test
    void createUpdateAndDeleteAnAppSyncApi() {
        cloudFormation("CreateStack", STACK, TEMPLATE, Map.of("FieldLogLevel", "ERROR"));
        String created = describeStacks(STACK, "CREATE_COMPLETE");

        String apiId = outputValue(created, "ApiId");
        String functionId = outputValue(created, "FunctionId");
        String apiKey = outputValue(created, "ApiKey");

        // Every dependent resource is wired through these; the literal "LogicalId.Attr" is what an
        // unset attribute yields, so a real id is the assertion that matters.
        assertNotEquals("GraphQlApi.ApiId", apiId);
        assertNotEquals("GraphQlFnGetMessages.FunctionId", functionId);
        // Ref is the API's ARN, as on AWS, whose registry schema names Arn the primary identifier;
        // Fn::GetAtt ApiId keeps the bare id that the child resources take.
        assertEquals(outputValue(created, "ApiArn"), outputValue(created, "ApiRef"));
        assertTrue(outputValue(created, "ApiRef").endsWith(":apis/" + apiId),
                "Ref should be the api's ARN: " + outputValue(created, "ApiRef"));
        assertEquals(outputValue(created, "ApiKeyArn"), outputValue(created, "ApiKeyRef"));
        assertTrue(outputValue(created, "ApiKeyRef").endsWith(":apis/" + apiId + "/apikeys/" + apiKey),
                "Ref should be the key's ARN: " + outputValue(created, "ApiKeyRef"));
        assertEquals("accountDB", outputValue(created, "DataSourceName"));
        assertTrue(outputValue(created, "GraphQLUrl").contains(apiId),
                "GraphQLUrl should address the api: " + outputValue(created, "GraphQLUrl"));

        appSync("/v1/apis/" + apiId)
            .statusCode(200)
            .body("graphqlApi.name", equalTo("appsync-cfn-it-api"))
            .body("graphqlApi.authenticationType", equalTo("API_KEY"))
            .body("graphqlApi.logConfig.fieldLogLevel", equalTo("ERROR"));

        // The schema resource waits for compilation, so by the time the stack completes the SDL is
        // queryable rather than still PROCESSING.
        appSync("/v1/apis/" + apiId + "/schemacreation").statusCode(200).body("status", equalTo("SUCCESS"));

        // Free-form map: the variable names are data and must not be camelised into oblivion.
        appSync("/v1/apis/" + apiId + "/environmentVariables")
            .statusCode(200)
            .body("environmentVariables.STRIPE_PRODUCT_SMALL_ID", equalTo("prod_small"));

        appSync("/v1/apis/" + apiId + "/datasources/publicApiAuthKeysTable")
            .statusCode(200)
            .body("dataSource.type", equalTo("AMAZON_DYNAMODB"))
            // dynamodbConfig, not dynamoDBConfig: the one member AWS does not lower-camelise.
            .body("dataSource.dynamodbConfig.tableName", equalTo("appsync-cfn-it-auth-keys"));

        appSync("/v1/apis/" + apiId + "/datasources/accountDB")
            .statusCode(200)
            .body("dataSource.type", equalTo("RELATIONAL_DATABASE"))
            .body("dataSource.relationalDatabaseConfig.rdsHttpEndpointConfig.dbClusterIdentifier",
                    equalTo("appsync-cfn-it-cluster"))
            .body("dataSource.relationalDatabaseConfig.rdsHttpEndpointConfig.databaseName",
                    equalTo("accountdb"));

        appSync("/v1/apis/" + apiId + "/functions/" + functionId)
            .statusCode(200)
            .body("functionConfiguration.name", equalTo("Query_getMessages_0"))
            .body("functionConfiguration.dataSourceName", equalTo("accountDB"))
            .body("functionConfiguration.runtime.name", equalTo("APPSYNC_JS"));

        // A PIPELINE resolver names no data source and reaches its data through the function above.
        appSync("/v1/apis/" + apiId + "/types/Query/resolvers/getMessages")
            .statusCode(200)
            .body("resolver.kind", equalTo("PIPELINE"))
            .body("resolver.pipelineConfig.functions[0]", equalTo(functionId))
            .body("resolver.runtime.name", equalTo("APPSYNC_JS"))
            .body("resolver.code", notNullValue());

        assertNotEquals("GraphQlApiKey.ApiKey", apiKey);
        appSync("/v1/apis/" + apiId + "/apikeys")
            .statusCode(200)
            .body("apiKeys[0].id", equalTo(apiKey))
            .body("apiKeys[0].description", equalTo("integration"));

        cloudFormation("UpdateStack", STACK, TEMPLATE, Map.of("FieldLogLevel", "ALL"));
        String updated = describeStacks(STACK, "UPDATE_COMPLETE");

        // Nothing is replaced by a second deploy: the same API, data source and function, updated
        // in place. Re-creating instead would answer 400 on the duplicate name.
        assertEquals(apiId, outputValue(updated, "ApiId"));
        assertEquals(functionId, outputValue(updated, "FunctionId"));
        appSync("/v1/apis/" + apiId).statusCode(200).body("graphqlApi.logConfig.fieldLogLevel", equalTo("ALL"));
        appSync("/v1/apis/" + apiId + "/types/Query/resolvers/getMessages")
            .statusCode(200)
            .body("resolver.pipelineConfig.functions[0]", equalTo(functionId));

        cloudFormation("DeleteStack", STACK, null, Map.of());
        CfnStackWaits.awaitStackDeleted(STACK);

        appSync("/v1/apis/" + apiId).statusCode(404);
    }

    /**
     * An update that drops an AppSync property clears it, and one the stack never declared keeps
     * the value set outside it. Run through CreateStack and UpdateStack so the previous template's
     * properties, evaluated under its conditions, reach the provisioner the way they do for a user:
     * a {@code Fn::If} that chose {@code AWS::NoValue} on the first template counts as not declared.
     */
    @Test
    void anUpdateClearsWhatTheNewTemplateDropsAndKeepsWhatTheStackNeverDeclared() {
        cloudFormation("CreateStack", REMOVAL_STACK, REMOVAL_FIRST, Map.of());
        CfnStackWaits.awaitStatus(REMOVAL_STACK, "CREATE_COMPLETE");
        String apiId = outputValue(describeStacks(REMOVAL_STACK, "CREATE_COMPLETE"), "ApiId");

        appSync("/v1/apis/" + apiId)
            .statusCode(200)
            .body("graphqlApi.ownerContact", equalTo("platform-team"))
            .body("graphqlApi.introspectionConfig", nullValue());

        // Set outside the stack, which the first template left to AWS::NoValue.
        given().contentType("application/json").header("Authorization", APPSYNC_AUTH)
            .body("{\"name\":\"appsync-cfn-removal-it-api\",\"authenticationType\":\"API_KEY\","
                    + "\"introspectionConfig\":\"DISABLED\"}")
        .when().post("/v1/apis/" + apiId).then().statusCode(200);

        cloudFormation("UpdateStack", REMOVAL_STACK, REMOVAL_SECOND, Map.of());
        CfnStackWaits.awaitStatus(REMOVAL_STACK, "UPDATE_COMPLETE");

        appSync("/v1/apis/" + apiId)
            .statusCode(200)
            .body("graphqlApi.ownerContact", nullValue())
            .body("graphqlApi.introspectionConfig", equalTo("DISABLED"));

        cloudFormation("DeleteStack", REMOVAL_STACK, null, Map.of());
        CfnStackWaits.awaitStackDeleted(REMOVAL_STACK);
    }

    /**
     * A failing later resource rolls an AppSync stack back: each type gets back the member the
     * update changed and the member it cleared, an API key its expiry and description, and the
     * data source the update created is deleted.
     */
    @Test
    void aFailingLaterResourceRestoresWhatTheUpdateChangedAndCleared() {
        cloudFormation("CreateStack", ROLLBACK_STACK, ROLLBACK_FIRST, Map.of());
        CfnStackWaits.awaitStatus(ROLLBACK_STACK, "CREATE_COMPLETE");
        String created = describeStacks(ROLLBACK_STACK, "CREATE_COMPLETE");
        String apiId = outputValue(created, "ApiId");
        String functionId = outputValue(created, "FunctionId");
        String keyId = appSync("/v1/apis/" + apiId + "/apikeys").extract().path("apiKeys[0].id");
        long expires = ((Number) appSync("/v1/apis/" + apiId + "/apikeys").extract()
                .path("apiKeys[0].expires")).longValue();

        long newExpiry = Instant.now().plus(30, ChronoUnit.DAYS).getEpochSecond();
        cloudFormation("UpdateStack", ROLLBACK_STACK, ROLLBACK_SECOND.formatted(newExpiry), Map.of());
        CfnStackWaits.awaitStatus(ROLLBACK_STACK, "UPDATE_ROLLBACK_COMPLETE");

        appSync("/v1/apis/" + apiId)
            .statusCode(200)
            .body("graphqlApi.queryDepthLimit", equalTo(10))
            .body("graphqlApi.ownerContact", equalTo("platform-team"));
        appSync("/v1/apis/" + apiId + "/datasources/rollbackDs")
            .statusCode(200)
            .body("dataSource.description", equalTo("first"))
            .body("dataSource.serviceRoleArn", equalTo("arn:aws:iam::000000000000:role/rollback-it"));
        appSync("/v1/apis/" + apiId + "/functions/" + functionId)
            .statusCode(200)
            .body("functionConfiguration.requestMappingTemplate", equalTo("first request"))
            .body("functionConfiguration.responseMappingTemplate", equalTo("first response"));
        appSync("/v1/apis/" + apiId + "/types/Query/resolvers/getMessages")
            .statusCode(200)
            .body("resolver.requestMappingTemplate", equalTo("first request"))
            .body("resolver.responseMappingTemplate", equalTo("first response"));
        appSync("/v1/apis/" + apiId + "/apikeys")
            .statusCode(200)
            .body("apiKeys[0].id", equalTo(keyId))
            .body("apiKeys[0].description", equalTo("first"))
            .body("apiKeys[0].expires", equalTo((int) expires));
        appSync("/v1/apis/" + apiId + "/datasources/createdByTheUpdate").statusCode(404);

        cloudFormation("DeleteStack", ROLLBACK_STACK, null, Map.of());
        CfnStackWaits.awaitStackDeleted(ROLLBACK_STACK);
    }

    private static void cloudFormation(String action, String stackName, String template,
            Map<String, String> parameters) {
        RequestSpecification request = cfn(action, stackName).header("Authorization", CFN_AUTH);
        if (template != null) {
            request.formParam("TemplateBody", template);
        }
        int index = 1;
        for (Map.Entry<String, String> parameter : parameters.entrySet()) {
            request.formParam("Parameters.member." + index + ".ParameterKey", parameter.getKey());
            request.formParam("Parameters.member." + index + ".ParameterValue", parameter.getValue());
            index++;
        }
        request.when().post("/").then().statusCode(200);
    }

    private static String describeStacks(String stackName, String expectedStatus) {
        CfnStackWaits.awaitStatus(stackName, expectedStatus, CFN_AUTH);
        return cfn("DescribeStacks", stackName).header("Authorization", CFN_AUTH)
        .when().post("/").then().statusCode(200)
            .body(containsString("<StackStatus>" + expectedStatus + "</StackStatus>"))
            .extract().asString();
    }

    private static String outputValue(String xml, String key) {
        return XmlParser.extractPairs(xml, "Outputs", "OutputKey", "OutputValue").get(key);
    }

    private static ValidatableResponse appSync(String path) {
        return given().header("Authorization", APPSYNC_AUTH).when().get(path).then();
    }
}
