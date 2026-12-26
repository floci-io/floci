package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testutil.LogCapture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for the SAM Transform processor logic.
 */
@ResourceLock(ParallelLocks.PORTS)
class SamTransformProcessorTest {

    private ObjectMapper objectMapper;
    private SamTransformProcessor processor;

    @BeforeEach
    void setUp() {
        objectMapper = JacksonConfig.jsonMapper();
        processor = new SamTransformProcessor(objectMapper);
    }

    @Test
    void webFunctionUsesSuppliedRoleAndDefaultEndpoint() {
        JsonNode template = objectMapper.readTree("""
                {"Transform":"AWS::Serverless-2016-10-31","Resources":{
                  "Site":{"Type":"AWS::Serverless::WebFunction","Condition":"Deploy","Properties":{
                    "Runtime":"nodejs24.x","AuthType":"IamAuth","ExecutionRoleArn":{"Ref":"RoleArn"},
                    "CodeUri":{"Bucket":{"Ref":"Code"},"Key":"server.zip","Version":"v1"},
                    "Timeout":45,"EntryPoint":"server.js","EnvironmentVariables":{"PORT_NUMBER":8080}
                  }}
                }}
                """);
        JsonNode resources = processor.expandSamTemplate(template).path("Resources");
        assertEquals(3, resources.size());
        assertFalse(resources.has("SiteRole"));
        assertEquals("AWS::Lambda::WebFunction", resources.at("/Site/Type").asString());
        assertEquals("AWS::Lambda::WebFunctionRevision", resources.at("/SiteRevision/Type").asString());
        assertEquals("AWS::Lambda::WebFunctionEndpoint", resources.at("/SiteEndpoint/Type").asString());
        for (JsonNode resource : resources) {
            assertEquals("Deploy", resource.path("Condition").asString());
        }
        assertEquals("Retain", resources.at("/SiteRevision/UpdateReplacePolicy").asString());
        JsonNode revision = resources.at("/SiteRevision/Properties");
        assertEquals("Site", revision.at("/FunctionName/Ref").asString());
        assertEquals(objectMapper.readTree("""
                {"Bucket":{"Ref":"Code"},"Key":"server.zip","VersionId":"v1"}
                """), revision.at("/BuildConfig/CodeConfig/S3Object"));
        assertEquals(objectMapper.readTree("""
                {"ExecutionRoleArn":{"Ref":"RoleArn"},"TimeoutSeconds":45,
                 "EnvironmentVariables":{"PORT_NUMBER":"8080","AWS_LAMBDA_NODEJS_ENTRYPOINT":"server.js"}}
                """), revision.path("ServiceConfig"));
        JsonNode endpoint = resources.at("/SiteEndpoint/Properties");
        assertEquals("Site", endpoint.at("/FunctionName/Ref").asString());
        assertEquals("prod", endpoint.path("EndpointName").asString());
        assertEquals("HomeRegion", endpoint.path("EndpointType").asString());
        assertEquals("IamAuth", endpoint.path("AuthType").asString());
        assertEquals(objectMapper.readTree("""
                [{"RevisionId":{"Fn::GetAtt":["SiteRevision","RevisionId"]},"Weight":100}]
                """), endpoint.path("RevisionWeights"));
    }

    @Test
    void webFunctionPreservesExplicitRoutingAndRevisionPolicy() {
        JsonNode template = objectMapper.readTree("""
                {"Transform":"AWS::Serverless-2016-10-31","Resources":{
                  "Site":{"Type":"AWS::Serverless::WebFunction","UpdateReplacePolicy":"Delete","Properties":{
                    "FunctionName":"site","Runtime":"nodejs24.x","AuthType":"IamAuth",
                    "CodeUri":"s3://packages/app.zip?versionId=v2","AutoDeploymentMode":"Disabled",
                    "RevisionWeights":{"rev-abcde":100}
                  }}
                }}
                """);
        JsonNode resources = processor.expandSamTemplate(template).path("Resources");
        assertEquals("site", resources.at("/Site/Properties/FunctionName").asString());
        assertEquals("Delete", resources.at("/SiteRevision/UpdateReplacePolicy").asString());
        assertEquals("v2", resources.at("/SiteRevision/Properties/BuildConfig/CodeConfig/S3Object/VersionId").asString());
        assertEquals(objectMapper.readTree("[\"Site\",\"SiteRevision\"]"), resources.at("/SiteEndpoint/DependsOn"));
        assertEquals(objectMapper.readTree("""
                [{"RevisionId":"rev-abcde","Weight":100}]
                """), resources.at("/SiteEndpoint/Properties/RevisionWeights"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '~', textBlock = """
            {} | Either 'InlineCode' or 'CodeUri' must be set.
            {"InlineCode":"hello"} | 'InlineCode' is not yet supported for 'AWS::Serverless::WebFunction'. Please use 'CodeUri' instead.
            {"InlineCode":"hello","CodeUri":"s3://b/k"} | Only one of 'InlineCode' or 'CodeUri' can be set.
            {"CodeUri":{}} | 'CodeUri' requires Bucket and Key properties to be specified.
            {"CodeUri":"local/"} | 'CodeUri' is not a valid S3 Uri of the form 's3://bucket/key' with optional versionId query parameter.
            {"CodeUri":"s3://b/k","RevisionWeights":{"rev-abcde":100}} | 'RevisionWeights' cannot be specified when 'AutoDeploymentMode' is 'LatestRevision'.
            {"CodeUri":"s3://b/k","AutoDeploymentMode":"Disabled"} | 'RevisionWeights' must be specified when 'AutoDeploymentMode' is 'Disabled'. Set 'AutoDeploymentMode' to 'LatestRevision' to route all traffic to the latest revision.
            {"CodeUri":{"Ref":"Package"}} | 'CodeUri' requires Bucket and Key properties to be specified.
            {"CodeUri":"s3://b/k","AutoDeploymentMode":"Latest"} | 'AutoDeploymentMode' must be one of ['LatestRevision', 'Disabled'], got 'Latest'.
            {"CodeUri":"s3://b/k","AutoDeploymentMode":{"Ref":"Mode"}} | 'AutoDeploymentMode' must be one of ['LatestRevision', 'Disabled'], got 'Manual'.
            {"CodeUri":"s3://b/k","AutoDeploymentMode":{"Fn::If":["C","Disabled","LatestRevision"]}} | 'AutoDeploymentMode' must resolve to one of ['LatestRevision', 'Disabled'] at transform time; unresolved intrinsic functions are not supported because it is not passed through to CloudFormation.
            {"CodeUri":"s3://b/k","EndpointType":"MultiRegion"} | 'AutoDeploymentMode' must be 'Disabled' when 'EndpointType' is 'MultiRegion'.
            {"CodeUri":"s3://b/k","AutoDeploymentMode":"Disabled","EndpointType":{"Fn::If":["C","PerRegion","HomeRegion"]}} | 'RevisionWeights' must be specified when 'AutoDeploymentMode' is 'Disabled'. Set 'AutoDeploymentMode' to 'LatestRevision' to route all traffic to the latest revision.
            {"CodeUri":"s3://b/k","AutoDeploymentMode":"Disabled","RevisionWeights":{"Fn::If":["C",{"r":100},{"q":100}]}} | 'RevisionWeights' does not support top-level intrinsic functions; provide a map of revision IDs to weights (e.g., {"rev-id": 100}). Intrinsic functions may be used for individual weight values.
            {"CodeUri":"s3://b/k","EntryPoint":"server.js","EnvironmentVariables":{"Fn::If":["C",{"A":"1"},{"Ref":"AWS::NoValue"}]}} | 'EntryPoint' cannot be used when 'EnvironmentVariables' is an intrinsic function.
            """)
    void webFunctionRejectsInvalidCodeOrRouting(String properties, String reason) {
        JsonNode template = objectMapper.readTree("""
                {"Transform":"AWS::Serverless-2016-10-31","Resources":{
                  "App":{"Type":"AWS::Serverless::WebFunction","Properties":%s}},
                 "Parameters":{"Package":{"Type":"String","Default":"s3://b/k"},
                               "Mode":{"Type":"String","Default":"Manual"}},
                 "Globals":{"WebFunction":{"Runtime":"nodejs24.x","AuthType":"IamAuth"}}}
                """.formatted(properties));
        AwsException error = assertThrows(AwsException.class, () -> processor.expandSamTemplate(template));
        assertEquals(400, error.getHttpStatus());
        assertEquals("ValidationError", error.getErrorCode());
        assertEquals("Resource with id [App] is invalid. " + reason, error.getMessage());
    }

    @Test
    void webFunctionKeepsAConditionalEnvironmentMap() {
        JsonNode template = objectMapper.readTree("""
                {"Transform":"AWS::Serverless-2016-10-31","Resources":{
                  "Site":{"Type":"AWS::Serverless::WebFunction","Properties":{
                    "Runtime":"nodejs24.x","AuthType":"IamAuth","CodeUri":"s3://packages/app.zip",
                    "EnvironmentVariables":{"Fn::If":["HasEnv",{"STAGE":"dev"},{"Ref":"AWS::NoValue"}]}}}
                }}
                """);
        JsonNode resources = processor.expandSamTemplate(template).path("Resources");
        assertEquals(template.at("/Resources/Site/Properties/EnvironmentVariables"),
                resources.at("/SiteRevision/Properties/ServiceConfig/EnvironmentVariables"));
    }

    @Test
    void webFunctionWritesTheNodeEntryPointVariableForAPythonRuntime() {
        JsonNode template = objectMapper.readTree("""
                {"Transform":"AWS::Serverless-2016-10-31","Resources":{
                  "Site":{"Type":"AWS::Serverless::WebFunction","Properties":{
                    "Runtime":"python3.14","AuthType":"IamAuth","CodeUri":"s3://packages/app.zip",
                    "EntryPoint":"app.py"}}
                }}
                """);
        JsonNode resources = processor.expandSamTemplate(template).path("Resources");
        assertEquals(objectMapper.readTree("""
                {"AWS_LAMBDA_NODEJS_ENTRYPOINT":"app.py"}
                """), resources.at("/SiteRevision/Properties/ServiceConfig/EnvironmentVariables"));
    }

    @Test
    void webFunctionCannotOverwriteAnExistingEndpointLogicalId() {
        JsonNode template = objectMapper.readTree("""
                {"Transform":"AWS::Serverless-2016-10-31","Resources":{
                  "Site":{"Type":"AWS::Serverless::WebFunction","Properties":{
                    "Runtime":"nodejs24.x","AuthType":"IamAuth","CodeUri":"s3://packages/app.zip"}},
                  "SiteEndpoint":{"Type":"AWS::S3::Bucket"}
                }}
                """);
        AwsException error = assertThrows(AwsException.class, () -> processor.expandSamTemplate(template));
        assertEquals(400, error.getHttpStatus());
        assertEquals("ValidationError", error.getErrorCode());
        assertEquals("Transforming resource with id [Site] attempts to create a new resource with id [SiteEndpoint]"
                + " and type \"AWS::Lambda::WebFunctionEndpoint\". A resource with that id already exists within this template."
                + " Please use a different id for that resource.", error.getMessage());
    }

    @Test
    void hasSamTransform_withStringTransform() throws Exception {
        JsonNode template = objectMapper.readTree("""
            {"Transform": "AWS::Serverless-2016-10-31", "Resources": {}}
            """);
        assertTrue(processor.hasSamTransform(template));
    }

    @Test
    void hasSamTransform_withArrayTransform() throws Exception {
        JsonNode template = objectMapper.readTree("""
            {"Transform": ["AWS::Serverless-2016-10-31", "AWS::Other"], "Resources": {}}
            """);
        assertTrue(processor.hasSamTransform(template));
    }

    @Test
    void hasSamTransform_withoutTransform() throws Exception {
        JsonNode template = objectMapper.readTree("""
            {"Resources": {"MyBucket": {"Type": "AWS::S3::Bucket"}}}
            """);
        assertFalse(processor.hasSamTransform(template));
    }

    @Test
    void hasSamTransform_withDifferentTransform() throws Exception {
        JsonNode template = objectMapper.readTree("""
            {"Transform": "AWS::Include", "Resources": {}}
            """);
        assertFalse(processor.hasSamTransform(template));
    }

    @Test
    void expandSamTemplate_functionWithInlineCode() throws Exception {
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Resources": {
                "MyFunc": {
                  "Type": "AWS::Serverless::Function",
                  "Properties": {
                    "Handler": "index.handler",
                    "Runtime": "nodejs20.x",
                    "InlineCode": "exports.handler = async () => ({});"
                  }
                }
              }
            }
            """);

        JsonNode expanded = processor.expandSamTemplate(template);

        // Transform should be removed
        assertTrue(expanded.path("Transform").isMissingNode());

        // Should have Lambda function and IAM role
        JsonNode resources = expanded.path("Resources");
        assertTrue(resources.has("MyFunc"));
        assertTrue(resources.has("MyFuncRole"));

        assertEquals("AWS::Lambda::Function", resources.path("MyFunc").path("Type").asString());
        assertEquals("AWS::IAM::Role", resources.path("MyFuncRole").path("Type").asString());

        // Lambda should have ZipFile code from InlineCode
        JsonNode lambdaProps = resources.path("MyFunc").path("Properties");
        assertEquals("index.handler", lambdaProps.path("Handler").asString());
        assertEquals("nodejs20.x", lambdaProps.path("Runtime").asString());
        assertEquals("exports.handler = async () => ({});",
                lambdaProps.path("Code").path("ZipFile").asString());

        // Role should reference the generated role via Fn::GetAtt
        JsonNode roleRef = lambdaProps.path("Role");
        assertTrue(roleRef.has("Fn::GetAtt"));
        assertEquals("MyFuncRole", roleRef.path("Fn::GetAtt").get(0).asString());
        assertEquals("Arn", roleRef.path("Fn::GetAtt").get(1).asString());
    }

    @Test
    void expandSamTemplate_autoPublishAliasGeneratesVersionAndAlias() throws Exception {
        // AutoPublishAlias must expand into the Version + Alias pair real SAM generates. Dropping it
        // leaves the function with only $LATEST, so an alias-qualified invoke (<function>:production,
        // which the declaration exists to enable) fails with "Alias not found" long after the deploy
        // reported CREATE_COMPLETE.
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Resources": {
                "MyFunc": {
                  "Type": "AWS::Serverless::Function",
                  "Properties": {
                    "Handler": "index.handler",
                    "Runtime": "nodejs20.x",
                    "AutoPublishAlias": "production",
                    "InlineCode": "exports.handler = async () => ({});"
                  }
                }
              }
            }
            """);

        JsonNode resources = processor.expandSamTemplate(template).path("Resources");

        // SAM's id: the first ten hex digits of the SHA-1 of {"ZipFile": ...} as sorted compact JSON.
        String versionId = "MyFuncVersion102360dfc3";
        assertTrue(resources.has(versionId), resources.toString());
        assertEquals("AWS::Lambda::Version", resources.path(versionId).path("Type").asString());
        assertEquals("MyFunc",
                resources.path(versionId).path("Properties").path("FunctionName").path("Ref").asString());

        // Suffix is sanitize()d, so the logical id stays alphanumeric — see the alias-name case
        // below, where the raw name would otherwise leak a '-' into it.
        assertTrue(resources.has("MyFuncAliasProduction"));
        JsonNode aliasProps = resources.path("MyFuncAliasProduction").path("Properties");
        assertEquals("AWS::Lambda::Alias", resources.path("MyFuncAliasProduction").path("Type").asString());
        // The alias NAME itself is untouched — only the logical id is sanitized.
        assertEquals("production", aliasProps.path("Name").asString());
        assertEquals("MyFunc", aliasProps.path("FunctionName").path("Ref").asString());

        assertEquals(objectMapper.readTree("[\"" + versionId + "\",\"Version\"]"),
                aliasProps.path("FunctionVersion").path("Fn::GetAtt"));
    }

    @Test
    void expandSamTemplate_autoPublishAliasResolvesReferenceableProperty() throws Exception {
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Resources": {
                "FnPermission": {
                  "Type": "AWS::Lambda::Permission",
                  "Properties": {
                    "Action": "lambda:InvokeFunction",
                    "FunctionName": {"Ref": "Fn.Alias"},
                    "Principal": "events.amazonaws.com"
                  }
                },
                "Fn": {
                  "Type": "AWS::Serverless::Function",
                  "Properties": {
                    "Handler": "index.handler",
                    "Runtime": "nodejs22.x",
                    "AutoPublishAlias": "live",
                    "InlineCode": "exports.handler = async () => ({});"
                  }
                }
              },
              "Outputs": {
                "AliasArn": {"Value": {"Ref": "Fn.Alias"}},
                "FunctionName": {"Value": {"Ref": "Fn"}}
              }
            }
            """);

        JsonNode expanded = processor.expandSamTemplate(template);
        assertEquals("FnAliasLive", expanded.path("Resources").path("FnPermission")
                .path("Properties").path("FunctionName").path("Ref").asString());
        assertEquals("FnAliasLive", expanded.path("Outputs").path("AliasArn")
                .path("Value").path("Ref").asString());
        assertEquals("Fn", expanded.path("Outputs").path("FunctionName")
                .path("Value").path("Ref").asString());
    }

    @Test
    void expandSamTemplate_autoPublishAliasReferenceUsesGeneratedIdAfterCollision() throws Exception {
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Resources": {
                "FnAliasLive": {"Type": "AWS::S3::Bucket"},
                "Fn": {
                  "Type": "AWS::Serverless::Function",
                  "Properties": {
                    "Handler": "index.handler",
                    "Runtime": "nodejs22.x",
                    "AutoPublishAlias": "live",
                    "InlineCode": "exports.handler = async () => ({});"
                  }
                },
                "FnPermission": {
                  "Type": "AWS::Lambda::Permission",
                  "Properties": {"FunctionName": {"Ref": "Fn.Alias"}}
                }
              }
            }
            """);

        JsonNode resources = processor.expandSamTemplate(template).path("Resources");
        assertEquals("AWS::S3::Bucket", resources.path("FnAliasLive").path("Type").asString());
        assertEquals("AWS::Lambda::Alias", resources.path("FnAliasLive2").path("Type").asString());
        assertEquals("FnAliasLive2", resources.path("FnPermission").path("Properties")
                .path("FunctionName").path("Ref").asString());
    }

    /** The ids are the ones SAM gives the same function. */
    @Test
    void expandSamTemplate_autoPublishAliasVersionIdFollowsSamsHashInput() throws Exception {
        String template = """
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Resources": {
                "MyFunc": {
                  "Type": "AWS::Serverless::Function",
                  "Properties": {
                    "Handler": "index.handler", "Runtime": "nodejs20.x", "AutoPublishAlias": "live",
                    "InlineCode": "%s"%s
                  }
                }
              }
            }
            """;
        String code = "exports.handler = async () => ({});";

        assertEquals("MyFuncVersion102360dfc3", publishedVersionId(template.formatted(code, "")));
        assertEquals("MyFuncVersion102360dfc3", publishedVersionId(template.formatted(code, ", \"Timeout\": 9")),
                "Timeout is outside SAM's hash input, so changing it publishes no version");
        assertEquals("MyFuncVersion390d0d3f1c",
                publishedVersionId(template.formatted("exports.handler = async () => ({ changed: true });", "")));
        assertEquals("MyFuncVersion450730da1b", publishedVersionId(template.formatted(code,
                ", \"MemorySize\": 256, \"Environment\": {\"Variables\": {\"STAGE\": \"dev\"}}")));
        assertEquals("MyFuncVersionccaa7bd288", publishedVersionId(template.formatted(code,
                ", \"Environment\": {\"Variables\": {\"STAGE\": \"dev\", \"APP\": \"orders\"}}")),
                "nested keys are sorted too");
    }

    /**
     * SAM also hashes a function's SnapStart when its ApplyOn is anything but "None", so turning
     * SnapStart on names a new version; absent, empty or "None" leaves the id unchanged. With
     * AutoPublishAliasAllProperties it is hashed like every other property.
     */
    @Test
    void expandSamTemplate_autoPublishAliasVersionIdIncludesAppliedSnapStart() throws Exception {
        String template = """
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Resources": {
                "MyFunc": {
                  "Type": "AWS::Serverless::Function",
                  "Properties": {
                    "Handler": "index.handler", "Runtime": "java21", "AutoPublishAlias": "live",
                    "InlineCode": "exports.handler = async () => ({});"%s
                  }
                }
              }
            }
            """;
        String snapStart = ", \"SnapStart\": {\"ApplyOn\": \"PublishedVersions\"}";

        assertEquals("MyFuncVersiona8f283d3fa", publishedVersionId(template.formatted(snapStart)));
        assertEquals("MyFuncVersion2154246fbb",
                publishedVersionId(template.formatted(", \"MemorySize\": 256" + snapStart)));
        assertEquals("MyFuncVersion3c4b5efba5",
                publishedVersionId(template.formatted(", \"SnapStart\": {\"ApplyOn\": null}")),
                "a null ApplyOn is not None, so SAM hashes it");
        for (String off : List.of("", ", \"SnapStart\": {\"ApplyOn\": \"None\"}", ", \"SnapStart\": {}")) {
            assertEquals("MyFuncVersion102360dfc3", publishedVersionId(template.formatted(off)), off);
        }
        String allProperties = ", \"AutoPublishAliasAllProperties\": true";
        // The SHA-1 of the properties the transform gives the function, as sorted compact JSON:
        // {"Code":{"ZipFile":"..."},"Handler":"index.handler","Role":{"Fn::GetAtt":["MyFuncRole","Arn"]},
        // "Runtime":"java21"}
        assertEquals("MyFuncVersionef5795a086", publishedVersionId(template.formatted(allProperties)));
        assertEquals("MyFuncVersion60f02511cd",
                publishedVersionId(template.formatted(allProperties + ", \"Timeout\": 9")),
                "every property is hashed, Timeout included");
        assertEquals("MyFuncVersion6c94e3ab8d",
                publishedVersionId(template.formatted(allProperties + ", \"SnapStart\": {\"ApplyOn\": \"None\"}")),
                "SnapStart is hashed whatever its ApplyOn");
        assertEquals("MyFuncVersion102360dfc3",
                publishedVersionId(template.formatted(", \"AutoPublishAliasAllProperties\": false")),
                "false hashes as if the property were absent");
    }

    /**
     * SAM hashes the code with every character outside printable ASCII, DEL included, written as a
     * lowercase hex escape (JSON's short escapes such as a newline's stay short), and a character
     * beyond the Basic Multilingual Plane as its surrogate pair.
     */
    @Test
    void expandSamTemplate_autoPublishAliasVersionIdEscapesTheCodeAsSamDoes() throws Exception {
        String template = """
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Resources": {
                "MyFunc": {
                  "Type": "AWS::Serverless::Function",
                  "Properties": {
                    "Handler": "index.handler", "Runtime": "nodejs20.x", "AutoPublishAlias": "live",
                    "InlineCode": "%s"
                  }
                }
              }
            }
            """;

        assertEquals("MyFuncVersion307c99f964", publishedVersionId(template.formatted(
                "exports.handler = async () => ({ msg: 'caf\u00e9 \u2192 ok' });")));
        assertEquals("MyFuncVersion3bd79f6f3e", publishedVersionId(template.formatted("a\u007fb\\u001fc")));
        assertEquals("MyFuncVersion3d3709555d", publishedVersionId(template.formatted("x \uD83D\uDE00")));
    }

    /**
     * SAM resolves parameters only in the code: one that only {@code Environment} or
     * {@code MemorySize} uses is hashed as the {@code Ref}, so changing its value publishes nothing.
     */
    @Test
    void expandSamTemplate_autoPublishAliasVersionIdIgnoresParametersOutsideTheCode() throws Exception {
        String template = """
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Parameters": {"Release": {"Type": "String"}, "Memory": {"Type": "Number"}},
              "Resources": {
                "MyFunc": {
                  "Type": "AWS::Serverless::Function",
                  "Properties": {
                    "Handler": "index.handler", "Runtime": "nodejs20.x", "AutoPublishAlias": "live",
                    "CodeUri": "s3://artifacts/app.zip", "MemorySize": {"Ref": "Memory"},
                    "Environment": {"Variables": {"RELEASE": {"Ref": "Release"}}}
                  }
                }
              }
            }
            """;

        assertEquals(publishedVersionId(template, Map.of("Release", "1", "Memory", "128")),
                publishedVersionId(template, Map.of("Release", "2", "Memory", "256")));
    }

    /**
     * A given {@code AutoPublishCodeSha256} names the version: SAM takes its first ten characters
     * and hashes nothing else, so the code alone no longer names the version.
     */
    @Test
    void expandSamTemplate_autoPublishCodeSha256TakesTheHashesPlace() throws Exception {
        String template = """
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Resources": {
                "MyFunc": {
                  "Type": "AWS::Serverless::Function",
                  "Properties": {
                    "Handler": "index.handler", "Runtime": "nodejs20.x", "AutoPublishAlias": "live",
                    "InlineCode": "%s", "AutoPublishCodeSha256": "%s"
                  }
                }
              }
            }
            """;
        String code = "exports.handler = async () => ({});";
        String sha = "6b86b273ff34fce19d6b804eff5a3f5747ada4eaa22f1d49c01e52ddb7875b4b";

        assertEquals("MyFuncVersion6b86b273ff", publishedVersionId(template.formatted(code, sha)));
        assertEquals("MyFuncVersion6b86b273ff",
                publishedVersionId(template.formatted("exports.handler = async () => ({ changed: true });", sha)),
                "a code change under the same AutoPublishCodeSha256 keeps the version");
        assertEquals("MyFuncVersionabc", publishedVersionId(template.formatted(code, "abc")));
        assertEquals("MyFuncVersion102360dfc3", publishedVersionId(template.formatted(code, "")),
                "an empty AutoPublishCodeSha256 gives no hash, so the code is hashed");
    }

    /**
     * SAM refuses an AutoPublishCodeSha256 that is not a string: on any function when it is neither a
     * string nor a one-key object, and with AutoPublishAlias when it does not resolve to a string.
     */
    @Test
    void expandSamTemplate_autoPublishCodeSha256MustBeAString() throws Exception {
        String template = """
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Resources": {
                "Bucket": {"Type": "AWS::S3::Bucket"},
                "MyFunc": {
                  "Type": "AWS::Serverless::Function",
                  "Properties": {
                    "Handler": "index.handler", "Runtime": "nodejs20.x",%s
                    "InlineCode": "exports.handler = async () => ({});", "AutoPublishCodeSha256": %s
                  }
                }
              }
            }
            """;
        String alias = " \"AutoPublishAlias\": \"live\",";

        AwsException number = assertThrows(AwsException.class,
                () -> processor.expandSamTemplate(objectMapper.readTree(template.formatted("", "12"))));
        assertEquals("ValidationError", number.getErrorCode());
        assertEquals("Resource with id [MyFunc] is invalid. Type of property 'AutoPublishCodeSha256' is invalid.",
                number.getMessage(), "checked whether or not the function publishes a version");
        assertEquals("Resource with id [MyFunc] is invalid. Type of property 'AutoPublishCodeSha256' is invalid.",
                assertThrows(AwsException.class, () -> publishedVersionId(template.formatted(alias,
                        "{\"Fn::Sub\": \"a\", \"Fn::Join\": [\"\", []]}"))).getMessage());
        for (String unresolved : List.of("{\"Fn::GetAtt\": [\"Bucket\", \"Arn\"]}", "{\"Sha\": \"abc\"}")) {
            assertEquals("Resource with id [MyFunc] is invalid. AutoPublishCodeSha256 must be a string",
                    assertThrows(AwsException.class, () -> publishedVersionId(template.formatted(alias, unresolved)))
                            .getMessage(), unresolved);
        }
        assertEquals("Resource with id [MyFuncVersion1.2.3-rc] is invalid. Logical ids must be alphanumeric.",
                assertThrows(AwsException.class, () -> publishedVersionId(template.formatted(alias, "\"1.2.3-rc\"")))
                        .getMessage());
        assertEquals("MyFuncVersionabcdefghij", publishedVersionId(template.formatted(alias, "\"abcdefghij-x\"")),
                "only the first ten characters name the version");
    }

    /** As in SAM, the function's Description reaches the Lambda function as written. */
    @Test
    void expandSamTemplate_functionDescriptionIsCopiedToTheFunction() throws Exception {
        String template = """
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Parameters": {"Purpose": {"Type": "String", "Default": "orders"}},
              "Resources": {
                "MyFunc": {
                  "Type": "AWS::Serverless::Function",
                  "Properties": {
                    "Handler": "index.handler", "Runtime": "nodejs20.x",
                    "InlineCode": "exports.handler = async () => ({});"%s
                  }
                }
              }
            }
            """;

        assertEquals("\"Orders API\"", functionDescription(template.formatted(", \"Description\": \"Orders API\"")));
        assertEquals("{\"Ref\":\"Purpose\"}", functionDescription(template.formatted(
                ", \"Description\": {\"Ref\": \"Purpose\"}")), "an intrinsic function is left to CloudFormation");
        assertEquals("\"Orders API\"", functionDescription(template.formatted(
                ", \"Description\": \"Orders API\", \"AutoPublishAlias\": \"live\"")),
                "AutoPublishAlias without AutoPublishCodeSha256 leaves it as written");
        assertEquals("\"Orders API\"", functionDescription(template.formatted(
                ", \"Description\": \"Orders API\", \"AutoPublishCodeSha256\": \"abc\"")),
                "AutoPublishCodeSha256 without AutoPublishAlias leaves it as written");
        assertTrue(processor.expandSamTemplate(objectMapper.readTree(template.formatted(""))).path("Resources")
                .path("MyFunc").path("Properties").path("Description").isMissingNode());
        String allProperties = ", \"AutoPublishAlias\": \"live\", \"AutoPublishAliasAllProperties\": true";
        assertNotEquals(publishedVersionId(template.formatted(allProperties + ", \"Description\": \"first\"")),
                publishedVersionId(template.formatted(allProperties + ", \"Description\": \"second\"")),
                "under AutoPublishAliasAllProperties a new Description names a new version");
    }

    /**
     * With AutoPublishAlias, SAM appends a given AutoPublishCodeSha256 to the function's Description, so
     * that a new value alone changes the function and a version publishes for it. A function without a
     * description gets the bare hash, a plain string gets the hash after a space, and an intrinsic
     * function is wrapped in an Fn::Join with the hash.
     */
    @Test
    void expandSamTemplate_autoPublishCodeSha256IsAppendedToTheDescription() throws Exception {
        String template = """
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Parameters": {
                "AutoPublishCodeSha256": {"Type": "String",
                  "Default": "6b86b273ff34fce19d6b804eff5a3f5747ada4eaa22f1d49c01e52ddb7875b4b"},
                "Purpose": {"Type": "String", "Default": "orders"}
              },
              "Resources": {
                "MyFunc": {
                  "Type": "AWS::Serverless::Function",
                  "Properties": {
                    "Handler": "index.handler", "Runtime": "nodejs20.x", "AutoPublishAlias": "live",
                    "InlineCode": "exports.handler = async () => ({});", "AutoPublishCodeSha256": %s%s
                  }
                }
              }
            }
            """;
        String sha = "6b86b273ff34fce19d6b804eff5a3f5747ada4eaa22f1d49c01e52ddb7875b4b";
        String ref = "{\"Ref\": \"AutoPublishCodeSha256\"}";

        assertEquals("\"" + sha + "\"", functionDescription(template.formatted(ref, "")));
        assertEquals("\"My testing description " + sha + "\"",
                functionDescription(template.formatted(ref, ", \"Description\": \"My testing description\"")));
        assertEquals("{\"Fn::Join\":[\" \",[{\"Fn::Join\":[\":\",[\"a\",\"b\",\"c\"]]},\"" + sha + "\"]]}",
                functionDescription(template.formatted(ref,
                        ", \"Description\": {\"Fn::Join\": [\":\", [\"a\", \"b\", \"c\"]]}")));

        assertEquals("\"payments abc\"", functionDescription(template.formatted("\"abc\"",
                ", \"Description\": {\"Ref\": \"Purpose\"}"), Map.of("Purpose", "payments")),
                "a parameter is resolved first, as SAM resolves it");
        assertEquals("{\"Fn::Join\":[\" \",[{\"Fn::Sub\":\"payments handler\"},\"abc\"]]}",
                functionDescription(template.formatted("\"abc\"", ", \"Description\": {\"Fn::Sub\": "
                        + "\"${Purpose} handler\"}"), Map.of("Purpose", "payments")),
                "any other intrinsic function stays, with its parameters resolved");
        assertEquals("\"abc\"", functionDescription(template.formatted("\"abc\"", ", \"Description\": \"\"")));
        assertEquals("\"orders\"", functionDescription(template.formatted("\"\"", ", \"Description\": \"orders\"")),
                "an empty AutoPublishCodeSha256 appends nothing");
        assertEquals("{\"Ref\":\"Purpose\"}", functionDescription(template.formatted("\"\"",
                ", \"Description\": {\"Ref\": \"Purpose\"}"), Map.of("Purpose", "payments")),
                "with nothing appended the Description stays as written");
        assertEquals("\"Shared abc\"", functionDescription(template.formatted("\"abc\"", "").replace("\"Resources\"",
                "\"Globals\": {\"Function\": {\"Description\": \"Shared\"}}, \"Resources\"")),
                "a Description from Globals takes the value too");
        assertEquals("\"orders \"", functionDescription(template.formatted(ref, ", \"Description\": \"orders\""),
                Map.of("AutoPublishCodeSha256", "")),
                "SAM tests the property as written, so a Ref to an empty value still appends it");
        assertEquals("\"\"", functionDescription(template.formatted(ref, ""), Map.of("AutoPublishCodeSha256", "")),
                "and a function without a Description gets an empty one");
    }

    private String functionDescription(String template) throws Exception {
        return functionDescription(template, Map.of());
    }

    private String functionDescription(String template, Map<String, String> parameterValues) throws Exception {
        return processor.expandSamTemplate(objectMapper.readTree(template), parameterValues).path("Resources")
                .path("MyFunc").path("Properties").path("Description").toString();
    }

    /** SAM's types for the other version properties, and VersionDeletionPolicy needs AutoPublishAlias. */
    @Test
    void expandSamTemplate_versionPropertiesHaveSamsTypes() throws Exception {
        String template = """
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Parameters": {"Policy": {"Type": "String", "Default": "Retain"}},
              "Resources": {
                "MyFunc": {
                  "Type": "AWS::Serverless::Function",
                  "Properties": {
                    "Handler": "index.handler", "Runtime": "nodejs20.x",
                    "InlineCode": "exports.handler = async () => ({});"%s
                  }
                }
              }
            }
            """;
        String alias = ", \"AutoPublishAlias\": \"live\"";

        for (String allProperties : List.of("\"true\"", "1", "{\"Ref\": \"HashAll\"}")) {
            assertEquals("Resource with id [MyFunc] is invalid. Type of property 'AutoPublishAliasAllProperties' "
                            + "is invalid.",
                    assertThrows(AwsException.class, () -> processor.expandSamTemplate(objectMapper.readTree(
                            template.formatted(alias + ", \"AutoPublishAliasAllProperties\": " + allProperties))))
                            .getMessage(), allProperties);
        }
        assertEquals("Resource with id [MyFunc] is invalid. Property 'VersionDeletionPolicy' should be a one of the "
                        + "strings: 'Delete' or 'Retain'.",
                assertThrows(AwsException.class, () -> processor.expandSamTemplate(objectMapper.readTree(
                        template.formatted(alias + ", \"VersionDeletionPolicy\": \"retain\"")))).getMessage());
        assertEquals("Resource with id [MyFunc] is invalid. 'VersionDeletionPolicy' requires 'AutoPublishAlias'.",
                assertThrows(AwsException.class, () -> processor.expandSamTemplate(objectMapper.readTree(
                        template.formatted(", \"VersionDeletionPolicy\": \"Retain\"")))).getMessage());
        assertEquals("{\"Ref\":\"Policy\"}", processor.expandSamTemplate(objectMapper.readTree(
                        template.formatted(alias + ", \"VersionDeletionPolicy\": {\"Ref\": \"Policy\"}")))
                .path("Resources").path("MyFuncVersion102360dfc3").path("DeletionPolicy").toString(),
                "an intrinsic function is copied unresolved, as SAM copies it");
    }

    /** As in SAM, a given AutoPublishCodeSha256 names the version under AutoPublishAliasAllProperties too. */
    @Test
    void expandSamTemplate_autoPublishCodeSha256OutranksAutoPublishAliasAllProperties() throws Exception {
        String template = """
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Resources": {
                "MyFunc": {
                  "Type": "AWS::Serverless::Function",
                  "Properties": {
                    "Handler": "index.handler", "Runtime": "nodejs20.x", "AutoPublishAlias": "live",
                    "AutoPublishAliasAllProperties": true, "AutoPublishCodeSha256": "abc123",
                    "InlineCode": "exports.handler = async () => ({});", "Timeout": %d
                  }
                }
              }
            }
            """;

        assertEquals("MyFuncVersionabc123", publishedVersionId(template.formatted(3)));
        assertEquals("MyFuncVersionabc123", publishedVersionId(template.formatted(9)));
    }

    /** Globals.Function carries AutoPublishAliasAllProperties and VersionDeletionPolicy, as SAM's do. */
    @Test
    void expandSamTemplate_versionPropertiesComeFromGlobals() throws Exception {
        JsonNode resources = processor.expandSamTemplate(objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Globals": {"Function": {"AutoPublishAlias": "live", "AutoPublishAliasAllProperties": true,
                "VersionDeletionPolicy": "Delete"}},
              "Resources": {
                "MyFunc": {
                  "Type": "AWS::Serverless::Function",
                  "Properties": {"Handler": "index.handler", "Runtime": "nodejs20.x",
                    "InlineCode": "exports.handler = async () => ({});"}
                }
              }
            }
            """)).path("Resources");

        // Without AutoPublishAliasAllProperties the id is MyFuncVersion102360dfc3.
        assertEquals("[\"MyFuncVersionb6788accf2\",\"Version\"]", resources.path("MyFuncAliasLive")
                .path("Properties").path("FunctionVersion").path("Fn::GetAtt").toString());
        assertEquals("Delete", resources.path("MyFuncVersionb6788accf2").path("DeletionPolicy").asString());
    }

    /** SAM's Globals do not take AutoPublishCodeSha256, which would name every function's version. */
    @Test
    void expandSamTemplate_globalsRefuseAutoPublishCodeSha256() throws Exception {
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Globals": {"Function": {"AutoPublishAlias": "live", "AutoPublishCodeSha256": "release1234"}},
              "Resources": {
                "MyFunc": {
                  "Type": "AWS::Serverless::Function",
                  "Properties": {"Handler": "index.handler", "Runtime": "nodejs20.x",
                    "InlineCode": "exports.handler = async () => ({});"}
                }
              }
            }
            """);

        AwsException refused = assertThrows(AwsException.class, () -> processor.expandSamTemplate(template));
        assertEquals("ValidationError", refused.getErrorCode());
        assertEquals("'Globals' section is invalid. 'AutoPublishCodeSha256' is not a supported property of "
                + "'Function'.", refused.getMessage());
    }

    /**
     * SAM gives the version the function's VersionDescription as its Description, as written, so
     * CloudFormation resolves an intrinsic function in it. The function does not take it, and
     * without AutoPublishAlias there is no version to take it.
     */
    @Test
    void expandSamTemplate_versionDescriptionDescribesTheVersion() throws Exception {
        String template = """
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Parameters": {"Release": {"Type": "String", "Default": "1"}},
              "Resources": {
                "MyFunc": {
                  "Type": "AWS::Serverless::Function",
                  "Properties": {
                    "Handler": "index.handler", "Runtime": "nodejs20.x",%s
                    "InlineCode": "exports.handler = async () => ({});", "VersionDescription": %s
                  }
                }
              }
            }
            """;
        String alias = " \"AutoPublishAlias\": \"live\",";

        JsonNode resources = processor.expandSamTemplate(objectMapper.readTree(
                template.formatted(alias, "\"first release\""))).path("Resources");
        assertEquals("first release",
                resources.path("MyFuncVersion102360dfc3").path("Properties").path("Description").asString());
        assertFalse(resources.path("MyFunc").path("Properties").has("Description"), "the function takes no description");
        assertEquals("{\"Fn::Sub\":\"release ${Release}\"}", versionProperties(template.formatted(alias,
                "{\"Fn::Sub\": \"release ${Release}\"}")).path("Description").toString(),
                "an intrinsic function is copied unresolved, as SAM copies it");
        assertEquals("\"\"", versionProperties(template.formatted(alias, "\"\"")).path("Description").toString(),
                "SAM keeps an empty value");
        assertFalse(versionProperties(template.formatted(alias, "null")).has("Description"),
                "SAM drops a null value");

        JsonNode unpublished = processor.expandSamTemplate(objectMapper.readTree(
                template.formatted("", "\"first release\""))).path("Resources");
        assertTrue(unpublished.has("MyFuncRole"));
        assertEquals(2, unpublished.size(), "only the function and its role: " + unpublished);
        assertFalse(unpublished.path("MyFunc").path("Properties").has("Description"));
    }

    /** The version resource SAM's translator gives this function, id and Description included. */
    @Test
    void expandSamTemplate_versionDescriptionGivesSamsVersionResource() throws Exception {
        JsonNode resources = processor.expandSamTemplate(objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Resources": {
                "MinimalFunction": {
                  "Type": "AWS::Serverless::Function",
                  "Properties": {
                    "CodeUri": "s3://sam-demo-bucket/hello.zip", "Handler": "hello.handler",
                    "Runtime": "python2.7", "AutoPublishAlias": "live", "VersionDescription": "sam-testing"
                  }
                }
              }
            }
            """)).path("Resources");

        assertEquals(objectMapper.readTree("""
            {"Type": "AWS::Lambda::Version", "DeletionPolicy": "Retain",
              "Properties": {"Description": "sam-testing", "FunctionName": {"Ref": "MinimalFunction"}}}
            """), resources.path("MinimalFunctionVersion640128d35d"), resources.toString());
    }

    /**
     * SAM leaves VersionDescription out of the version's id, by default, under
     * AutoPublishAliasAllProperties and beside a given AutoPublishCodeSha256, so a new one alone
     * names no new version. The version takes it without the AutoPublishCodeSha256.
     */
    @Test
    void expandSamTemplate_versionDescriptionIsNotPartOfTheVersionId() throws Exception {
        String template = """
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Resources": {
                "MyFunc": {
                  "Type": "AWS::Serverless::Function",
                  "Properties": {
                    "Handler": "index.handler", "Runtime": "nodejs20.x", "AutoPublishAlias": "live",
                    "InlineCode": "exports.handler = async () => ({});"%s%s
                  }
                }
              }
            }
            """;
        String described = ", \"VersionDescription\": \"first release\"";
        String codeSha256 = ", \"AutoPublishCodeSha256\": \"abc123\"";

        for (String versionProperty : List.of("", ", \"AutoPublishAliasAllProperties\": true", codeSha256)) {
            assertEquals(publishedVersionId(template.formatted(versionProperty, "")),
                    publishedVersionId(template.formatted(versionProperty, described)), versionProperty);
        }
        assertEquals("MyFuncVersion102360dfc3", publishedVersionId(template.formatted("", described)));
        assertEquals("first release", processor.expandSamTemplate(objectMapper.readTree(
                template.formatted(codeSha256, described))).path("Resources").path("MyFuncVersionabc123")
                .path("Properties").path("Description").asString());
    }

    /** SAM's Globals do not take VersionDescription either, which would describe every function's version. */
    @Test
    void expandSamTemplate_globalsRefuseVersionDescription() throws Exception {
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Globals": {"Function": {"AutoPublishAlias": "live", "VersionDescription": "every release"}},
              "Resources": {
                "MyFunc": {
                  "Type": "AWS::Serverless::Function",
                  "Properties": {"Handler": "index.handler", "Runtime": "nodejs20.x",
                    "InlineCode": "exports.handler = async () => ({});"}
                }
              }
            }
            """);

        AwsException refused = assertThrows(AwsException.class, () -> processor.expandSamTemplate(template));
        assertEquals("ValidationError", refused.getErrorCode());
        assertEquals("'Globals' section is invalid. 'VersionDescription' is not a supported property of "
                + "'Function'.", refused.getMessage());
    }

    private JsonNode versionProperties(String template) throws Exception {
        return processor.expandSamTemplate(objectMapper.readTree(template)).path("Resources")
                .path("MyFuncVersion102360dfc3").path("Properties");
    }

    /**
     * SAM retains each version it publishes unless the function sets a {@code DeletionPolicy}, which
     * the version and alias both take, or a {@code VersionDeletionPolicy}; a function on a capacity
     * provider defaults to {@code Delete}.
     */
    @Test
    void expandSamTemplate_autoPublishAliasVersionDeletionPolicyFollowsSam() throws Exception {
        String template = """
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Resources": {
                "MyFunc": {
                  "Type": "AWS::Serverless::Function",%s
                  "Properties": {
                    "Handler": "index.handler", "Runtime": "nodejs20.x", "AutoPublishAlias": "live",
                    "InlineCode": "exports.handler = async () => ({});"%s
                  }
                }
              }
            }
            """;

        JsonNode retained = processor.expandSamTemplate(objectMapper.readTree(template.formatted("", "")))
                .path("Resources");
        assertEquals("Retain", retained.path("MyFuncVersion102360dfc3").path("DeletionPolicy").asString());
        assertTrue(retained.path("MyFuncAliasLive").path("DeletionPolicy").isMissingNode(),
                "the alias takes only what the function declares");
        assertEquals("Delete", versionDeletionPolicy(template.formatted(
                " \"DeletionPolicy\": \"Delete\",", ", \"VersionDeletionPolicy\": \"Retain\"")));
        assertEquals("Delete", versionDeletionPolicy(template.formatted(
                "", ", \"VersionDeletionPolicy\": \"Delete\"")));
        assertEquals("Retain", versionDeletionPolicy(template.formatted(
                "", ", \"VersionDeletionPolicy\": \"Retain\"")));
        assertEquals("Delete", versionDeletionPolicy(template.formatted(
                "", ", \"CapacityProviderConfig\": {\"Arn\": \"capacity-provider-arn\"}")));
        assertEquals("Retain", versionDeletionPolicy(template.formatted("", ", \"VersionDeletionPolicy\": \"Retain\", "
                + "\"CapacityProviderConfig\": {\"Arn\": \"capacity-provider-arn\"}")));
    }

    private String versionDeletionPolicy(String template) throws Exception {
        return processor.expandSamTemplate(objectMapper.readTree(template)).path("Resources")
                .path("MyFuncVersion102360dfc3").path("DeletionPolicy").asString();
    }

    @Test
    void expandSamTemplate_autoPublishAliasVersionIdResolvesParameterReferencesInTheCode() throws Exception {
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Parameters": {"CodeKey": {"Type": "String", "Default": "v1/code.zip"}},
              "Resources": {
                "MyFunc": {
                  "Type": "AWS::Serverless::Function",
                  "Properties": {
                    "Handler": "index.handler", "Runtime": "nodejs20.x", "AutoPublishAlias": "live",
                    "CodeUri": {"Bucket": "artifacts", "Key": {"Ref": "CodeKey"}}
                  }
                }
              }
            }
            """);

        JsonNode resources = processor.expandSamTemplate(template, Map.of("CodeKey", "v2/code.zip"))
                .path("Resources");

        assertEquals("[\"MyFuncVersionf3ad9caea0\",\"Version\"]",
                resources.path("MyFuncAliasLive").path("Properties").path("FunctionVersion")
                        .path("Fn::GetAtt").toString());
        // SAM writes the resolved value into the function's Code; floci keeps the Ref, which
        // CloudFormation resolves to the same value. Resolving for the hash must not rewrite it.
        assertEquals("CodeKey", resources.path("MyFunc").path("Properties").path("Code").path("S3Key")
                .path("Ref").asString());
    }

    /**
     * A parameter reaches the hash the way SAM resolves it: as a {@code Ref}, as a {@code ${Name}}
     * in an {@code Fn::Sub}, under {@code AutoPublishAliasAllProperties} too, and in
     * {@code AutoPublishCodeSha256}. Otherwise a parameter-only update changes the function but
     * publishes no version, and the alias keeps the old code.
     */
    @Test
    void expandSamTemplate_autoPublishAliasVersionIdFollowsParametersInEveryForm() throws Exception {
        String template = """
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Parameters": {"Release": {"Type": "String"}},
              "Resources": {
                "MyFunc": {
                  "Type": "AWS::Serverless::Function",
                  "Properties": {
                    "Handler": "index.handler", "Runtime": "nodejs20.x", "AutoPublishAlias": "live",
                    "CodeUri": {"Bucket": "artifacts", "Key": %s}%s
                  }
                }
              }
            }
            """;
        String sub = "{\"Fn::Sub\": \"app-${Release}.zip\"}";
        String ref = "{\"Ref\": \"Release\"}";

        assertEquals(publishedVersionId(template.formatted("{\"Fn::Sub\": \"app-2.zip\"}", ""), Map.of()),
                publishedVersionId(template.formatted(sub, ""), Map.of("Release", "2")),
                "a substituted parameter hashes as its value");
        assertNotEquals(publishedVersionId(template.formatted(sub, ""), Map.of("Release", "1")),
                publishedVersionId(template.formatted(sub, ""), Map.of("Release", "2")));
        assertNotEquals(publishedVersionId(template.formatted(ref, ""), Map.of("Release", "1")),
                publishedVersionId(template.formatted(ref, ""), Map.of("Release", "2")));
        String allProperties = ", \"AutoPublishAliasAllProperties\": true";
        assertNotEquals(publishedVersionId(template.formatted(ref, allProperties), Map.of("Release", "1")),
                publishedVersionId(template.formatted(ref, allProperties), Map.of("Release", "2")));
        String codeSha = ", \"AutoPublishCodeSha256\": {\"Ref\": \"Release\"}";
        assertEquals("MyFuncVersion2",
                publishedVersionId(template.formatted("\"app.zip\"", codeSha), Map.of("Release", "2")));
        assertEquals(publishedVersionId(template.formatted("\"app.zip\"", ""), Map.of()),
                publishedVersionId(template.formatted("\"app.zip\"", codeSha), Map.of("Release", "")),
                "a Ref resolving to an empty value leaves the hash in place");
    }

    private String publishedVersionId(String template) throws Exception {
        return publishedVersionId(template, Map.of());
    }

    private String publishedVersionId(String template, Map<String, String> parameterValues) throws Exception {
        JsonNode resources = processor.expandSamTemplate(objectMapper.readTree(template), parameterValues)
                .path("Resources");
        return resources.path("MyFuncAliasLive").path("Properties").path("FunctionVersion")
                .path("Fn::GetAtt").get(0).asString();
    }

    /**
     * SAM itself refuses a template that already declares an id it generates; floci has always
     * renamed its generated resource instead, and the alias must still follow the generated version.
     */
    @Test
    void expandSamTemplate_autoPublishAliasUsesGeneratedVersionWhenLogicalIdCollides() throws Exception {
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Resources": {
                "MyFuncVersion102360dfc3": {"Type": "AWS::S3::Bucket"},
                "MyFunc": {
                  "Type": "AWS::Serverless::Function",
                  "Properties": {
                    "Handler": "index.handler", "Runtime": "nodejs20.x",
                    "AutoPublishAlias": {"Ref": "StageName"},
                    "InlineCode": "exports.handler = async () => ({});"
                  }
                }
              }
            }
            """);

        JsonNode resources = processor.expandSamTemplate(template).path("Resources");
        JsonNode versionRef = resources.path("MyFuncAlias").path("Properties")
                .path("FunctionVersion").path("Fn::GetAtt");
        String generatedVersion = versionRef.get(0).asString();
        assertEquals("MyFuncVersion102360dfc32", generatedVersion);
        assertEquals("AWS::S3::Bucket", resources.path("MyFuncVersion102360dfc3").path("Type").asString());
        assertEquals("AWS::Lambda::Version", resources.path(generatedVersion).path("Type").asString());
        assertEquals("Version", versionRef.get(1).asString());
        assertEquals("StageName", resources.path("MyFuncAlias").path("Properties")
                .path("Name").path("Ref").asString());
    }

    @Test
    void expandSamTemplate_withoutAutoPublishAliasGeneratesNeither() throws Exception {
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Resources": {
                "MyFunc": {
                  "Type": "AWS::Serverless::Function",
                  "Properties": {
                    "Handler": "index.handler",
                    "Runtime": "nodejs20.x",
                    "InlineCode": "exports.handler = async () => ({});"
                  }
                }
              }
            }
            """);

        JsonNode resources = processor.expandSamTemplate(template).path("Resources");

        Iterator<String> names = resources.propertyNames().iterator();
        while (names.hasNext()) {
            String name = names.next();
            String type = resources.path(name).path("Type").asString();
            assertNotEquals("AWS::Lambda::Version", type, name + " should not exist");
            assertNotEquals("AWS::Lambda::Alias", type, name + " should not exist");
        }
    }

    @Test
    void expandSamTemplate_autoPublishAliasFromIntrinsicPassesNodeThrough() throws Exception {
        // SAM allows an intrinsic alias name (e.g. !Ref StageName). The logical id needs a literal,
        // so it drops the suffix, but the node itself is passed through to Name for the template
        // engine to resolve at provision time.
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Parameters": {"StageName": {"Type": "String", "Default": "live"}},
              "Resources": {
                "MyFunc": {
                  "Type": "AWS::Serverless::Function",
                  "Properties": {
                    "Handler": "index.handler",
                    "Runtime": "nodejs20.x",
                    "AutoPublishAlias": {"Ref": "StageName"},
                    "InlineCode": "exports.handler = async () => ({});"
                  }
                }
              }
            }
            """);

        JsonNode resources = processor.expandSamTemplate(template).path("Resources");

        assertTrue(resources.has("MyFuncAlias"));
        assertEquals("StageName",
                resources.path("MyFuncAlias").path("Properties").path("Name").path("Ref").asString());
    }

    @Test
    void expandSamTemplate_autoPublishAliasWithSeparatorsYieldsAlphanumericLogicalId() throws Exception {
        // '-' and '_' are legal in a Lambda alias name but not in a CloudFormation logical id, so
        // the suffix has to be sanitized. Using the raw name emits "MyFuncAliasblue-green".
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Resources": {
                "MyFunc": {
                  "Type": "AWS::Serverless::Function",
                  "Properties": {
                    "Handler": "index.handler",
                    "Runtime": "nodejs20.x",
                    "AutoPublishAlias": "blue-green_2",
                    "InlineCode": "exports.handler = async () => ({});"
                  }
                }
              }
            }
            """);

        JsonNode resources = processor.expandSamTemplate(template).path("Resources");

        String aliasId = null;
        Iterator<String> names = resources.propertyNames().iterator();
        while (names.hasNext()) {
            String name = names.next();
            if ("AWS::Lambda::Alias".equals(resources.path(name).path("Type").asString())) {
                aliasId = name;
            }
        }
        assertNotNull(aliasId, "expansion emitted no AWS::Lambda::Alias");
        assertTrue(aliasId.matches("[A-Za-z0-9]+"),
                "logical id must be alphanumeric, was: " + aliasId);
        assertEquals("MyFuncAliasBlueGreen2", aliasId);

        // The alias name reaching Lambda keeps its separators — only the logical id is sanitized.
        assertEquals("blue-green_2", resources.path(aliasId).path("Properties").path("Name").asString());
    }

    @Test
    void expandSamTemplate_functionWithPackageTypeImage() throws Exception {
        // PackageType must be carried through to the expanded AWS::Lambda::Function: without it,
        // LambdaCfnProvisioner.buildLambdaDesiredState defaults PackageType to "Zip"
        // (resolveOrDefault(props, "PackageType", engine, "Zip")), which then forces Runtime/Handler
        // defaults (nodejs18.x / index.handler) onto a function that never had either — the function
        // gets created as a Zip function running the wrong runtime instead of the real container image.
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Resources": {
                "MyFunc": {
                  "Type": "AWS::Serverless::Function",
                  "Properties": {
                    "PackageType": "Image",
                    "ImageUri": "000000000000.dkr.ecr.us-east-1.localhost:4566/my-repo:latest"
                  }
                }
              }
            }
            """);

        JsonNode expanded = processor.expandSamTemplate(template);

        JsonNode lambdaProps = expanded.path("Resources").path("MyFunc").path("Properties");
        assertEquals("Image", lambdaProps.path("PackageType").asString());
        assertEquals("000000000000.dkr.ecr.us-east-1.localhost:4566/my-repo:latest",
                lambdaProps.path("Code").path("ImageUri").asString());
        // No Handler/Runtime were declared and none should be synthesized by the transform itself —
        // LambdaCfnProvisioner is responsible for not defaulting them once it sees
        // PackageType: Image (verified separately in CloudFormationIntegrationTest).
        assertTrue(lambdaProps.path("Handler").isMissingNode());
        assertTrue(lambdaProps.path("Runtime").isMissingNode());
    }

    @Test
    void expandSamTemplate_functionWithFileSystemConfig() throws Exception {
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Resources": {
                "MyFunc": {
                  "Type": "AWS::Serverless::Function",
                  "Properties": {
                    "Handler": "index.handler",
                    "Runtime": "nodejs20.x",
                    "InlineCode": "exports.handler = async () => ({});",
                    "VpcConfig": {
                      "SubnetIds": ["subnet-0123456789abcdef0"],
                      "SecurityGroupIds": ["sg-0123456789abcdef0"]
                    },
                    "FileSystemConfigs": [{
                      "Arn": "arn:aws:elasticfilesystem:us-east-1:000000000000:access-point/fsap-0123456789abcdef0",
                      "LocalMountPath": "/mnt/shared"
                    }]
                  }
                }
              }
            }
            """);

        JsonNode lambdaProps = processor.expandSamTemplate(template)
                .path("Resources").path("MyFunc").path("Properties");

        assertEquals("subnet-0123456789abcdef0",
                lambdaProps.path("VpcConfig").path("SubnetIds").get(0).asString());
        assertEquals("sg-0123456789abcdef0",
                lambdaProps.path("VpcConfig").path("SecurityGroupIds").get(0).asString());
        assertEquals("arn:aws:elasticfilesystem:us-east-1:000000000000:"
                        + "access-point/fsap-0123456789abcdef0",
                lambdaProps.path("FileSystemConfigs").get(0).path("Arn").asString());
        assertEquals("/mnt/shared",
                lambdaProps.path("FileSystemConfigs").get(0).path("LocalMountPath").asString());
    }

    @Test
    void expandSamTemplate_durableFunctionKeepsDurableAndLoggingConfig() throws Exception {
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Globals": {
                "Function": {
                  "LoggingConfig": {"LogFormat": "JSON", "ApplicationLogLevel": "DEBUG"}
                }
              },
              "Resources": {
                "DurableFn": {
                  "Type": "AWS::Serverless::Function",
                  "Properties": {
                    "Handler": "index.handler",
                    "Runtime": "python3.13",
                    "InlineCode": "def handler(e, c): return e",
                    "DurableConfig": {"ExecutionTimeout": 60, "RetentionPeriodInDays": 3}
                  }
                },
                "PlainFn": {
                  "Type": "AWS::Serverless::Function",
                  "Properties": {
                    "Handler": "index.handler",
                    "Runtime": "python3.13",
                    "InlineCode": "def handler(e, c): return e"
                  }
                }
              }
            }
            """);

        JsonNode resources = processor.expandSamTemplate(template).path("Resources");

        JsonNode durableProps = resources.path("DurableFn").path("Properties");
        assertEquals(objectMapper.readTree("{\"ExecutionTimeout\": 60, \"RetentionPeriodInDays\": 3}"),
                durableProps.path("DurableConfig"));
        assertEquals(objectMapper.readTree("{\"LogFormat\": \"JSON\", \"ApplicationLogLevel\": \"DEBUG\"}"),
                durableProps.path("LoggingConfig"));
        assertEquals(objectMapper.readTree("""
                [{"Fn::Sub": "arn:${AWS::Partition}:iam::aws:policy/service-role/AWSLambdaBasicDurableExecutionRolePolicy"}]
                """), resources.path("DurableFnRole").path("Properties").path("ManagedPolicyArns"));

        JsonNode plainProps = resources.path("PlainFn").path("Properties");
        assertTrue(plainProps.path("DurableConfig").isMissingNode());
        assertEquals("JSON", plainProps.path("LoggingConfig").path("LogFormat").asString());
        assertEquals(objectMapper.readTree("""
                [{"Fn::Sub": "arn:${AWS::Partition}:iam::aws:policy/service-role/AWSLambdaBasicExecutionRole"}]
                """), resources.path("PlainFnRole").path("Properties").path("ManagedPolicyArns"));
    }

    @Test
    void expandSamTemplate_functionWithImageConfig() throws Exception {
        // ImageConfig (EntryPoint/Command/WorkingDirectory overrides for a container-image
        // function) must also be carried through: LambdaCfnProvisioner
        // already reads it (putResolvedMapIfPresent(configRequest, props, "ImageConfig", ...)), but
        // the SAM transform previously dropped it, silently losing any container entry-point/command
        // override on a PackageType: Image SAM function.
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Resources": {
                "MyFunc": {
                  "Type": "AWS::Serverless::Function",
                  "Properties": {
                    "PackageType": "Image",
                    "ImageUri": "000000000000.dkr.ecr.us-east-1.localhost:4566/my-repo:latest",
                    "ImageConfig": {
                      "EntryPoint": ["/bootstrap"],
                      "Command": ["handler.main"],
                      "WorkingDirectory": "/var/task"
                    }
                  }
                }
              }
            }
            """);

        JsonNode expanded = processor.expandSamTemplate(template);

        JsonNode imageConfig = expanded.path("Resources").path("MyFunc").path("Properties").path("ImageConfig");
        assertEquals("/bootstrap", imageConfig.path("EntryPoint").get(0).asString());
        assertEquals("handler.main", imageConfig.path("Command").get(0).asString());
        assertEquals("/var/task", imageConfig.path("WorkingDirectory").asString());
    }

    @Test
    void expandSamTemplate_functionWithExplicitRole() throws Exception {
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Resources": {
                "MyFunc": {
                  "Type": "AWS::Serverless::Function",
                  "Properties": {
                    "Handler": "index.handler",
                    "Runtime": "nodejs20.x",
                    "InlineCode": "code",
                    "Role": "arn:aws:iam::123456789012:role/my-role"
                  }
                }
              }
            }
            """);

        JsonNode expanded = processor.expandSamTemplate(template);
        JsonNode resources = expanded.path("Resources");
        JsonNode lambdaProps = resources.path("MyFunc").path("Properties");

        // Should use the explicit role ARN
        assertEquals("arn:aws:iam::123456789012:role/my-role", lambdaProps.path("Role").asString());
        // Should NOT create a generated role resource
        assertFalse(resources.has("MyFuncRole"));
    }

    @Test
    void expandSamTemplate_functionWithS3CodeUri() throws Exception {
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Resources": {
                "MyFunc": {
                  "Type": "AWS::Serverless::Function",
                  "Properties": {
                    "Handler": "index.handler",
                    "Runtime": "nodejs20.x",
                    "CodeUri": "s3://my-bucket/code.zip"
                  }
                }
              }
            }
            """);

        JsonNode expanded = processor.expandSamTemplate(template);
        JsonNode code = expanded.path("Resources").path("MyFunc").path("Properties").path("Code");

        assertEquals("my-bucket", code.path("S3Bucket").asString());
        assertEquals("code.zip", code.path("S3Key").asString());
    }

    @Test
    void expandSamTemplate_functionWithHotReloadCodeUri() throws Exception {
        // Everything after the first slash is the key, so the documented double slash is what
        // keeps a hot-reload host path absolute; the pair must reach AWS::Lambda::Function intact.
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Resources": {
                "HotFunc": {
                  "Type": "AWS::Serverless::Function",
                  "Properties": {
                    "Handler": "index.handler",
                    "Runtime": "nodejs20.x",
                    "CodeUri": "s3://hot-reload//home/dev/project/dist"
                  }
                }
              }
            }
            """);

        JsonNode code = processor.expandSamTemplate(template)
                .path("Resources").path("HotFunc").path("Properties").path("Code");

        assertEquals("hot-reload", code.path("S3Bucket").asString());
        assertEquals("/home/dev/project/dist", code.path("S3Key").asString());
    }

    @Test
    void expandSamTemplate_functionPreservesMetadata() throws Exception {
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Resources": {
                "OrdersFunction": {
                  "Type": "AWS::Serverless::Function",
                  "Metadata": { "SamResourceId": "OrdersFunction" },
                  "Properties": {
                    "Handler": "index.handler",
                    "Runtime": "nodejs20.x",
                    "CodeUri": "s3://code-bucket/orders.zip"
                  }
                }
              }
            }
            """);

        JsonNode function = processor.expandSamTemplate(template).path("Resources").path("OrdersFunction");

        // SAM CLI writes SamResourceId in Metadata for every AWS::Serverless::* resource it
        // transforms, not only state machines; copyResourceLevelAttributes is called from every
        // arm's switch case (Function, SimpleTable, Api, HttpApi, StateMachine) so each carries it.
        assertEquals("OrdersFunction", function.path("Metadata").path("SamResourceId").asString(),
                "Metadata must survive the transform on the Function arm too");
    }

    @Test
    void expandSamTemplate_functionWithCodeUriObject() throws Exception {
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Resources": {
                "MyFunc": {
                  "Type": "AWS::Serverless::Function",
                  "Properties": {
                    "Handler": "index.handler",
                    "Runtime": "nodejs20.x",
                    "CodeUri": {
                      "Bucket": "my-bucket",
                      "Key": "path/to/code.zip",
                      "Version": "abc123"
                    }
                  }
                }
              }
            }
            """);

        JsonNode expanded = processor.expandSamTemplate(template);
        JsonNode code = expanded.path("Resources").path("MyFunc").path("Properties").path("Code");

        assertEquals("my-bucket", code.path("S3Bucket").asString());
        assertEquals("path/to/code.zip", code.path("S3Key").asString());
        assertEquals("abc123", code.path("S3ObjectVersion").asString());
    }

    @Test
    void expandSamTemplate_simpleTable() throws Exception {
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Resources": {
                "MyTable": {
                  "Type": "AWS::Serverless::SimpleTable",
                  "Properties": {
                    "TableName": "my-table",
                    "PrimaryKey": {
                      "Name": "pk",
                      "Type": "String"
                    }
                  }
                }
              }
            }
            """);

        JsonNode expanded = processor.expandSamTemplate(template);
        JsonNode resources = expanded.path("Resources");

        assertEquals("AWS::DynamoDB::Table", resources.path("MyTable").path("Type").asString());

        JsonNode tableProps = resources.path("MyTable").path("Properties");
        assertEquals("my-table", tableProps.path("TableName").asString());
        assertEquals("pk", tableProps.path("KeySchema").get(0).path("AttributeName").asString());
        assertEquals("HASH", tableProps.path("KeySchema").get(0).path("KeyType").asString());
        assertEquals("pk", tableProps.path("AttributeDefinitions").get(0).path("AttributeName").asString());
        assertEquals("S", tableProps.path("AttributeDefinitions").get(0).path("AttributeType").asString());
        assertEquals("PAY_PER_REQUEST", tableProps.path("BillingMode").asString());
    }

    @Test
    void expandSamTemplate_simpleTableWithDefaultKey() throws Exception {
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Resources": {
                "MyTable": {
                  "Type": "AWS::Serverless::SimpleTable",
                  "Properties": {
                    "TableName": "default-key-table"
                  }
                }
              }
            }
            """);

        JsonNode expanded = processor.expandSamTemplate(template);
        JsonNode tableProps = expanded.path("Resources").path("MyTable").path("Properties");

        // Default key should be "id" of type "S"
        assertEquals("id", tableProps.path("KeySchema").get(0).path("AttributeName").asString());
        assertEquals("S", tableProps.path("AttributeDefinitions").get(0).path("AttributeType").asString());
    }

    @Test
    void expandSamTemplate_api() throws Exception {
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Resources": {
                "MyApi": {
                  "Type": "AWS::Serverless::Api",
                  "Properties": {
                    "Name": "test-api",
                    "StageName": "prod"
                  }
                }
              }
            }
            """);

        JsonNode expanded = processor.expandSamTemplate(template);
        JsonNode resources = expanded.path("Resources");

        // Should create RestApi, Deployment, and Stage
        assertEquals("AWS::ApiGateway::RestApi", resources.path("MyApi").path("Type").asString());
        assertEquals("AWS::ApiGateway::Deployment", resources.path("MyApiDeployment").path("Type").asString());
        assertEquals("AWS::ApiGateway::Stage", resources.path("MyApiStage").path("Type").asString());

        // Stage should have the specified name
        assertEquals("prod",
                resources.path("MyApiStage").path("Properties").path("StageName").asString());
    }

    @Test
    void apiDeploymentReferenceResolvesToTheGeneratedDeployment() throws Exception {
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Resources": {
                "MyApi": {"Type": "AWS::Serverless::Api", "Properties": {"StageName": "prod"}},
                "Canary": {
                  "Type": "AWS::ApiGateway::Stage",
                  "Properties": {
                    "RestApiId": {"Ref": "MyApi"},
                    "StageName": "canary",
                    "DeploymentId": {"Ref": "MyApi.Deployment"}
                  }
                }
              },
              "Outputs": {
                "DeploymentId": {"Value": {"Ref": "MyApi.Deployment"}},
                "StageName": {"Value": {"Ref": "MyApi.Stage"}}
              }
            }
            """);

        JsonNode expanded = processor.expandSamTemplate(template);
        JsonNode resources = expanded.path("Resources");

        assertEquals("MyApiDeployment",
                resources.path("Canary").path("Properties").path("DeploymentId").path("Ref").asString());
        assertEquals(resources.path("MyApiStage").path("Properties").path("DeploymentId"),
                resources.path("Canary").path("Properties").path("DeploymentId"));
        assertEquals("MyApiDeployment", expanded.at("/Outputs/DeploymentId/Value/Ref").asString());
        assertEquals("MyApiStage", expanded.at("/Outputs/StageName/Value/Ref").asString());
    }

    @Test
    void apiStageDependenciesResolveForListsAndPreserveOtherResourceNames() throws Exception {
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Resources": {
                "Consumer": {
                  "Type": "AWS::SQS::Queue",
                  "DependsOn": ["ApiGammaStage", "Other"],
                  "Properties": {"QueueName": "ApiGammaStage"}
                },
                "Api": {"Type": "AWS::Serverless::Api", "Properties": {"StageName": "Gamma"}},
                "Other": {"Type": "AWS::SQS::Queue"}
              }
            }
            """);

        JsonNode resources = processor.expandSamTemplate(template).path("Resources");
        JsonNode consumer = resources.path("Consumer");

        assertEquals(List.of("ApiStage", "Other"), consumer.path("DependsOn").values().stream()
                .map(JsonNode::asString).toList());
        assertEquals("ApiGammaStage", consumer.path("Properties").path("QueueName").asString());
        assertEquals("Gamma", resources.path("ApiStage").path("Properties").path("StageName").asString());
    }

    @Test
    void apiStageDependencyKeepsAnExplicitlyDeclaredTarget() throws Exception {
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Resources": {
                "Consumer": {"Type": "AWS::SQS::Queue", "DependsOn": "ApiGammaStage"},
                "Api": {"Type": "AWS::Serverless::Api", "Properties": {"StageName": "Gamma"}},
                "ApiGammaStage": {"Type": "AWS::SQS::Queue"}
              }
            }
            """);

        JsonNode resources = processor.expandSamTemplate(template).path("Resources");

        assertEquals("ApiGammaStage", resources.path("Consumer").path("DependsOn").asString());
        assertEquals("AWS::SQS::Queue", resources.path("ApiGammaStage").path("Type").asString());
    }

    @Test
    void generatedStageOfAnotherApiDoesNotShadowTheRequestedStage() throws Exception {
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Resources": {
                "Api": {"Type": "AWS::Serverless::Api", "Properties": {"StageName": "Gamma"}},
                "Consumer": {"Type": "AWS::SQS::Queue", "DependsOn": "ApiGammaStage"},
                "ApiGamma": {
                  "Type": "AWS::Serverless::Api",
                  "DependsOn": "Consumer",
                  "Properties": {"StageName": "Delta"}
                }
              }
            }
            """);

        JsonNode resources = processor.expandSamTemplate(template).path("Resources");

        assertEquals("ApiStage", resources.path("Consumer").path("DependsOn").asString());
        assertEquals("Delta", resources.path("ApiGammaStage").path("Properties").path("StageName").asString());
        assertEquals("Consumer", resources.path("ApiGamma").path("DependsOn").asString());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void ambiguousStageDependencyRequiresAnExplicitTargetInEitherOrder(boolean reverseOrder) throws Exception {
        String first = """
                "A": {"Type": "AWS::Serverless::Api", "Properties": {"StageName": "BC"}}""";
        String second = """
                "AB": {"Type": "AWS::Serverless::Api", "Properties": {"StageName": "C"}}""";
        ObjectNode template = (ObjectNode) objectMapper.readTree("""
            {"Transform": "AWS::Serverless-2016-10-31", "Resources": {%s, %s}}
            """.formatted(reverseOrder ? second : first, reverseOrder ? first : second));
        ObjectNode resources = (ObjectNode) template.path("Resources");

        JsonNode stages = processor.expandSamTemplate(template).path("Resources");
        assertTrue(stages.has("AStage"));
        assertTrue(stages.has("ABStage"));

        ObjectNode consumer = resources.putObject("Consumer");
        consumer.put("Type", "AWS::SQS::Queue");
        consumer.putArray("DependsOn").add("ABCStage");
        AwsException error = assertThrows(AwsException.class, () -> processor.expandSamTemplate(template));
        assertEquals("ValidationError", error.getErrorCode());
        assertEquals("Ambiguous SAM REST API stage dependency 'ABCStage'.", error.getMessage());

        resources.putObject("ABCStage").put("Type", "AWS::SQS::Queue");
        JsonNode explicit = processor.expandSamTemplate(template).path("Resources");
        assertEquals("ABCStage", explicit.path("Consumer").path("DependsOn").get(0).asString());
        assertEquals("AWS::SQS::Queue", explicit.path("ABCStage").path("Type").asString());
    }

    @Test
    void expandSamTemplate_apiPreservesDefinitionBodyAsBody() throws Exception {
        // A route-bearing Api carries its routes in the inline OpenAPI DefinitionBody, which
        // must survive as the RestApi's Body: otherwise the deployed API serves no method.
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Resources": {
                "MyApi": {
                  "Type": "AWS::Serverless::Api",
                  "Properties": {
                    "DefinitionBody": {
                      "openapi": "3.0.1",
                      "paths": {
                        "/hello": { "get": { "x-amazon-apigateway-integration": { "type": "MOCK" } } }
                      }
                    }
                  }
                }
              }
            }
            """);

        JsonNode resources = processor.expandSamTemplate(template).path("Resources");

        JsonNode api = resources.path("MyApi");
        assertEquals("AWS::ApiGateway::RestApi", api.path("Type").asString());
        JsonNode body = api.path("Properties").path("Body");
        assertFalse(body.isMissingNode(), "DefinitionBody must be preserved as the RestApi Body");
        assertEquals("3.0.1", body.path("openapi").asString());
        assertTrue(body.path("paths").has("/hello"), "route definitions must survive the transform");
    }

    @Test
    void expandSamTemplate_apiMapsDefinitionUriToBodyS3Location() throws Exception {
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Resources": {
                "MyApi": {
                  "Type": "AWS::Serverless::Api",
                  "Properties": { "DefinitionUri": "s3://api-specs/openapi.yaml" }
                }
              }
            }
            """);

        JsonNode properties = processor.expandSamTemplate(template)
                .path("Resources").path("MyApi").path("Properties");

        assertTrue(properties.path("Body").isMissingNode(), "DefinitionUri must not become an inline Body");
        assertEquals("api-specs", properties.path("BodyS3Location").path("Bucket").asString());
        assertEquals("openapi.yaml", properties.path("BodyS3Location").path("Key").asString());
    }

    @Test
    void expandSamTemplate_apiWithBothDefinitionBodyAndDefinitionUriIsRejected() throws Exception {
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Resources": {
                "MyApi": {
                  "Type": "AWS::Serverless::Api",
                  "Properties": {
                    "DefinitionBody": { "openapi": "3.0.1", "paths": {} },
                    "DefinitionUri": "s3://api-specs/openapi.yaml"
                  }
                }
              }
            }
            """);

        AwsException exception = assertThrows(AwsException.class,
                () -> processor.expandSamTemplate(template));

        // Measured against real AWS, us-east-1, create-change-set: an Api declaring both
        // DefinitionBody and DefinitionUri is rejected, DefinitionUri named first, the same
        // order as the equivalent HttpApi message. floci must not silently prefer DefinitionBody
        // and emit Body with no error.
        assertEquals("ValidationError", exception.getErrorCode());
        assertEquals("Resource with id [MyApi] is invalid. Specify either 'DefinitionUri' "
                        + "or 'DefinitionBody' property and not both.",
                exception.getMessage());
    }

    @Test
    void expandSamTemplate_apiWithLocalDefinitionUriIsRejected() throws Exception {
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Resources": {
                "MyApi": {
                  "Type": "AWS::Serverless::Api",
                  "Properties": { "DefinitionUri": "./openapi.yaml" }
                }
              }
            }
            """);

        AwsException exception = assertThrows(AwsException.class,
                () -> processor.expandSamTemplate(template));

        // Measured against real AWS, us-east-1, create-change-set: a local-path DefinitionUri is
        // rejected with the same string-form wording the StateMachine and HttpApi arms already
        // carry, not silently accepted with no Body and no BodyS3Location.
        assertEquals("ValidationError", exception.getErrorCode());
        assertEquals("Resource with id [MyApi] is invalid. 'DefinitionUri' is not a valid S3 "
                        + "Uri of the form 's3://bucket/key' with optional versionId query "
                        + "parameter.",
                exception.getMessage());
    }

    @Test
    void expandSamTemplate_mixedResources() throws Exception {
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Resources": {
                "MyBucket": {
                  "Type": "AWS::S3::Bucket",
                  "Properties": {"BucketName": "my-bucket"}
                },
                "MyFunc": {
                  "Type": "AWS::Serverless::Function",
                  "Properties": {
                    "Handler": "index.handler",
                    "Runtime": "nodejs20.x",
                    "InlineCode": "code"
                  }
                }
              }
            }
            """);

        JsonNode expanded = processor.expandSamTemplate(template);
        JsonNode resources = expanded.path("Resources");

        // Standard resource should be preserved
        assertEquals("AWS::S3::Bucket", resources.path("MyBucket").path("Type").asString());
        assertEquals("my-bucket", resources.path("MyBucket").path("Properties").path("BucketName").asString());

        // SAM resource should be expanded
        assertEquals("AWS::Lambda::Function", resources.path("MyFunc").path("Type").asString());
        assertTrue(resources.has("MyFuncRole"));
    }

    @Test
    void expandSamTemplate_noTransform_returnsUnchanged() throws Exception {
        JsonNode template = objectMapper.readTree("""
            {
              "Resources": {
                "MyBucket": {
                  "Type": "AWS::S3::Bucket",
                  "Properties": {"BucketName": "my-bucket"}
                }
              }
            }
            """);

        JsonNode result = processor.expandSamTemplate(template);
        assertEquals(template, result);
    }

    @Test
    void expandSamTemplate_functionWithEnvironmentAndTimeout() throws Exception {
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Resources": {
                "MyFunc": {
                  "Type": "AWS::Serverless::Function",
                  "Properties": {
                    "Handler": "app.handler",
                    "Runtime": "python3.12",
                    "InlineCode": "def handler(e,c): pass",
                    "Timeout": 30,
                    "MemorySize": 512,
                    "Environment": {
                      "Variables": {
                        "TABLE": "my-table"
                      }
                    }
                  }
                }
              }
            }
            """);

        JsonNode expanded = processor.expandSamTemplate(template);
        JsonNode lambdaProps = expanded.path("Resources").path("MyFunc").path("Properties");

        assertEquals(30, lambdaProps.path("Timeout").asInt());
        assertEquals(512, lambdaProps.path("MemorySize").asInt());
        assertEquals("my-table", lambdaProps.path("Environment").path("Variables").path("TABLE").asString());
    }

    @Test
    void expandSamTemplate_functionWithSqsEvent() throws Exception {
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Resources": {
                "MyFunc": {
                  "Type": "AWS::Serverless::Function",
                  "Properties": {
                    "Handler": "index.handler",
                    "Runtime": "nodejs20.x",
                    "InlineCode": "code",
                    "Events": {
                      "SqsTrigger": {
                        "Type": "SQS",
                        "Properties": {
                          "Queue": "arn:aws:sqs:us-east-1:123456789012:my-queue",
                          "BatchSize": 10
                        }
                      }
                    }
                  }
                }
              }
            }
            """);

        JsonNode expanded = processor.expandSamTemplate(template);
        JsonNode resources = expanded.path("Resources");

        // Should create an EventSourceMapping
        assertTrue(resources.has("MyFuncSqsTrigger"));
        assertEquals("AWS::Lambda::EventSourceMapping",
                resources.path("MyFuncSqsTrigger").path("Type").asString());

        JsonNode esmProps = resources.path("MyFuncSqsTrigger").path("Properties");
        assertEquals("MyFunc", esmProps.path("FunctionName").path("Ref").asString());
        assertEquals("arn:aws:sqs:us-east-1:123456789012:my-queue",
                esmProps.path("EventSourceArn").asString());
        assertEquals(10, esmProps.path("BatchSize").asInt());
    }

    /** The push events SAM expands into a subscription or a rule, each with its invoke permission. */
    @Test
    void expandSamTemplate_functionWithSnsAndEventBridgeEvents() throws Exception {
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Resources": {
                "Topic": {"Type": "AWS::SNS::Topic"},
                "Bus": {"Type": "AWS::Events::EventBus", "Properties": {"Name": "repro-bus"}},
                "Worker": {
                  "Type": "AWS::Serverless::Function",
                  "Condition": "IsProd",
                  "Properties": {
                    "Handler": "index.handler",
                    "Runtime": "nodejs20.x",
                    "InlineCode": "code",
                    "Events": {
                      "FromSns": {
                        "Type": "SNS",
                        "Properties": {
                          "Topic": {"Ref": "Topic"},
                          "Region": "eu-west-1",
                          "FilterPolicy": {"source": ["repro"]},
                          "FilterPolicyScope": "MessageAttributes",
                          "RedrivePolicy": {"deadLetterTargetArn": "arn:aws:sqs:eu-west-1:123456789012:redrive"}
                        }
                      },
                      "FromBus": {
                        "Type": "EventBridgeRule",
                        "Properties": {
                          "EventBusName": {"Ref": "Bus"},
                          "RuleName": "repro-rule",
                          "Pattern": {"source": ["repro"]},
                          "Input": "{}",
                          "InputPath": "$.detail",
                          "RetryPolicy": {"MaximumEventAgeInSeconds": 3600},
                          "DeadLetterConfig": {"Type": "SQS", "QueueLogicalId": "BusDlq"}
                        }
                      },
                      "Nightly": {
                        "Type": "CloudWatchEvent",
                        "Properties": {"Pattern": {"source": ["nightly"]}, "Enabled": false}
                      },
                      "Paused": {
                        "Type": "CloudWatchEvent",
                        "Properties": {"Pattern": {"source": ["paused"]}, "State": "DISABLED"}
                      },
                      "Conditional": {
                        "Type": "EventBridgeRule",
                        "Properties": {
                          "Pattern": {"source": ["maybe"]},
                          "Enabled": {"Fn::If": ["IsProd", true, false]}
                        }
                      }
                    }
                  }
                }
              }
            }
            """);

        JsonNode resources = processor.expandSamTemplate(template).path("Resources");

        // SAM names the subscription and the rule for the event, with no Subscription or Rule suffix,
        // which is the id a template references.
        JsonNode subscription = resources.path("WorkerFromSns");
        assertEquals("AWS::SNS::Subscription", subscription.path("Type").asString());
        JsonNode subProps = subscription.path("Properties");
        assertEquals("Topic", subProps.path("TopicArn").path("Ref").asString());
        assertEquals("lambda", subProps.path("Protocol").asString());
        assertEquals("Worker", subProps.at("/Endpoint/Fn::GetAtt/0").asString());
        assertEquals("Arn", subProps.at("/Endpoint/Fn::GetAtt/1").asString());
        assertEquals("eu-west-1", subProps.path("Region").asString());
        assertEquals("MessageAttributes", subProps.path("FilterPolicyScope").asString());
        assertEquals("repro", subProps.at("/FilterPolicy/source/0").asString());
        assertEquals("arn:aws:sqs:eu-west-1:123456789012:redrive",
                subProps.at("/RedrivePolicy/deadLetterTargetArn").asString());
        JsonNode snsPermission = resources.path("WorkerFromSnsPermission");
        assertEquals("AWS::Lambda::Permission", snsPermission.path("Type").asString());
        assertEquals("lambda:InvokeFunction", snsPermission.at("/Properties/Action").asString());
        assertEquals("Worker", snsPermission.at("/Properties/FunctionName/Ref").asString());
        assertEquals("sns.amazonaws.com", snsPermission.at("/Properties/Principal").asString());
        assertEquals("Topic", snsPermission.at("/Properties/SourceArn/Ref").asString());

        JsonNode rule = resources.path("WorkerFromBus");
        assertEquals("AWS::Events::Rule", rule.path("Type").asString());
        JsonNode ruleProps = rule.path("Properties");
        assertEquals("Bus", ruleProps.path("EventBusName").path("Ref").asString());
        assertEquals("repro", ruleProps.at("/EventPattern/source/0").asString());
        assertEquals("repro-rule", ruleProps.path("Name").asString());
        assertEquals("ENABLED", ruleProps.path("State").asString());
        JsonNode target = ruleProps.path("Targets").path(0);
        assertEquals("WorkerFromBusLambdaTarget", target.path("Id").asString());
        assertEquals("Worker", target.at("/Arn/Fn::GetAtt/0").asString());
        assertEquals("{}", target.path("Input").asString());
        assertEquals("$.detail", target.path("InputPath").asString());
        assertEquals(3600, target.path("RetryPolicy").path("MaximumEventAgeInSeconds").asInt());
        JsonNode rulePermission = resources.path("WorkerFromBusPermission");
        assertEquals("events.amazonaws.com", rulePermission.at("/Properties/Principal").asString());
        assertEquals("WorkerFromBus", rulePermission.at("/Properties/SourceArn/Fn::GetAtt/0").asString());

        // Everything the events generate carries the function's Condition: a false one leaves the function
        // out of the stack, and a subscription or permission that still named it would not resolve.
        for (String generated : List.of("WorkerFromSns", "WorkerFromSnsPermission", "WorkerFromBus",
                "WorkerFromBusPermission", "BusDlq", "WorkerFromBusQueuePolicy", "WorkerNightly")) {
            assertEquals("IsProd", resources.path(generated).path("Condition").asString(), generated);
        }

        // A dead-letter queue SAM creates: the queue, a policy that lets this rule and nothing else send to
        // it, and the target pointing at the queue's ARN.
        assertEquals("AWS::SQS::Queue", resources.path("BusDlq").path("Type").asString());
        JsonNode queuePolicy = resources.path("WorkerFromBusQueuePolicy");
        assertEquals("AWS::SQS::QueuePolicy", queuePolicy.path("Type").asString());
        assertEquals("BusDlq", queuePolicy.at("/Properties/Queues/0/Ref").asString());
        assertEquals("2012-10-17", queuePolicy.at("/Properties/PolicyDocument/Version").asString());
        JsonNode statement = queuePolicy.at("/Properties/PolicyDocument/Statement/0");
        assertEquals("sqs:SendMessage", statement.path("Action").asString());
        assertEquals("Allow", statement.path("Effect").asString());
        assertEquals("events.amazonaws.com", statement.at("/Principal/Service").asString());
        assertEquals("BusDlq", statement.at("/Resource/Fn::GetAtt/0").asString());
        assertEquals("WorkerFromBus", statement.at("/Condition/ArnEquals/aws:SourceArn/Fn::GetAtt/0").asString());
        assertEquals("BusDlq", target.at("/DeadLetterConfig/Arn/Fn::GetAtt/0").asString());

        assertEquals("DISABLED", resources.path("WorkerNightly").at("/Properties/State").asString());
        assertEquals("DISABLED", resources.path("WorkerPaused").at("/Properties/State").asString());
        // An intrinsic Enabled keeps both branches instead of collapsing to the default of ENABLED.
        JsonNode conditionalState = resources.path("WorkerConditional").at("/Properties/State");
        assertEquals("IsProd", conditionalState.at("/Fn::If/0").asString());
        assertEquals("ENABLED", conditionalState.at("/Fn::If/1").asString());
        assertEquals("DISABLED", conditionalState.at("/Fn::If/2").asString());
    }

    /** Without a given target id or queue id, SAM derives both from the rule's logical id. */
    @Test
    void expandSamTemplate_eventBridgeTargetsAndQueueAreNamedForTheRule() throws Exception {
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Resources": {
                "Worker": {
                  "Type": "AWS::Serverless::Function",
                  "Properties": {
                    "Handler": "index.handler",
                    "Runtime": "nodejs20.x",
                    "InlineCode": "code",
                    "Events": {
                      "Queued": {
                        "Type": "EventBridgeRule",
                        "Properties": {
                          "Pattern": {"source": ["queued"]},
                          "Target": {"Id": "given-target-id"},
                          "DeadLetterConfig": {"Type": "SQS"}
                        }
                      },
                      "LongRunningEventNameThatPushesTheRuleIdPastWhatEventBridgeTakes": {
                        "Type": "EventBridgeRule",
                        "Properties": {"Pattern": {"source": ["long"]}}
                      }
                    }
                  }
                }
              }
            }
            """);

        JsonNode resources = processor.expandSamTemplate(template).path("Resources");

        JsonNode queued = resources.path("WorkerQueued").at("/Properties/Targets/0");
        assertEquals("given-target-id", queued.path("Id").asString());
        assertEquals("AWS::SQS::Queue", resources.path("WorkerQueuedQueue").path("Type").asString());
        assertEquals("WorkerQueuedQueue", queued.at("/DeadLetterConfig/Arn/Fn::GetAtt/0").asString());

        // A target id is 64 characters at most, and SAM trims the rule id rather than the suffix.
        String longTargetId = resources.path("WorkerLongRunningEventNameThatPushesTheRuleIdPastWhatEventBridgeTakes")
                .at("/Properties/Targets/0/Id").asString();
        assertEquals(64, longTargetId.length());
        assertTrue(longTargetId.endsWith("LambdaTarget"), longTargetId);
    }

    /** Without an {@code AutoPublishAlias} an event points at the function; with one, at the alias. */
    @Test
    void expandSamTemplate_snsAndEventBridgeEventsUseThePublishedAlias() throws Exception {
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Resources": {
                "Topic": {"Type": "AWS::SNS::Topic"},
                "Worker": {
                  "Type": "AWS::Serverless::Function",
                  "Properties": {
                    "Handler": "index.handler",
                    "Runtime": "nodejs20.x",
                    "InlineCode": "code",
                    "AutoPublishAlias": "live",
                    "Events": {
                      "FromSns": {"Type": "SNS", "Properties": {"Topic": {"Ref": "Topic"}}},
                      "Nightly": {"Type": "CloudWatchEvent", "Properties": {"Pattern": {"source": ["nightly"]}}}
                    }
                  }
                }
              }
            }
            """);

        JsonNode resources = processor.expandSamTemplate(template).path("Resources");
        assertEquals("AWS::Lambda::Alias", resources.path("WorkerAliasLive").path("Type").asString());

        // SAM's alias has no name to reference, so every event node is its Ref, whose value is the alias ARN.
        assertEquals("WorkerAliasLive", resources.at("/WorkerFromSns/Properties/Endpoint/Ref").asString());
        assertEquals("WorkerAliasLive",
                resources.at("/WorkerFromSnsPermission/Properties/FunctionName/Ref").asString());
        assertEquals("WorkerAliasLive", resources.at("/WorkerNightly/Properties/Targets/0/Arn/Ref").asString());
        assertEquals("WorkerAliasLive",
                resources.at("/WorkerNightlyPermission/Properties/FunctionName/Ref").asString());
    }

    /** The rejections SAM's translator makes for these events, rather than picking a value or dropping one. */
    @Test
    void expandSamTemplate_snsAndEventBridgeEventsRejectInvalidProperties() throws Exception {
        String template = """
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Resources": {
                "Worker": {
                  "Type": "AWS::Serverless::Function",
                  "Properties": {
                    "Handler": "index.handler",
                    "Runtime": "nodejs20.x",
                    "InlineCode": "code",
                    "Events": {"Nightly": {"Type": %s, "Properties": %s}}
                  }
                }
              }
            }
            """;
        // One property of the event, which each case below wraps into that event's Properties.
        String pattern = "\"Pattern\": {\"source\": [\"x\"]}";

        assertEquals("Resource with id [Worker] is invalid. Event with id [Nightly] is invalid. "
                        + "State and Enabled Properties cannot both be specified.",
                eventError(template.formatted("\"EventBridgeRule\"",
                        "{" + pattern + ", \"State\": \"ENABLED\", \"Enabled\": true}")));
        assertEquals("Resource with id [Worker] is invalid. Event with id [Nightly] is invalid. "
                        + "You can either define 'Arn' or 'Type' property of DeadLetterConfig.",
                eventError(template.formatted("\"EventBridgeRule\"",
                        "{" + pattern + ", \"DeadLetterConfig\": {\"Arn\":"
                                + " \"arn:aws:sqs:us-east-1:123456789012:q\", \"Type\": \"SQS\"}}")));
        assertEquals("Resource with id [Worker] is invalid. Event with id [Nightly] is invalid. "
                        + "The only valid value for 'Type' property of DeadLetterConfig is 'SQS'.",
                eventError(template.formatted("\"EventBridgeRule\"",
                        "{" + pattern + ", \"DeadLetterConfig\": {\"Type\": \"SNS\"}}")));
        assertEquals("Resource with id [Worker] is invalid. Event with id [Nightly] is invalid. "
                        + "No 'Arn' or 'Type' property provided for DeadLetterConfig.",
                eventError(template.formatted("\"CloudWatchEvent\"",
                        "{" + pattern + ", \"DeadLetterConfig\": {}}")));
        assertEquals("Resource with id [Worker] is invalid. Event with id [Nightly] is invalid. "
                        + "QueueLogicalId must be a string",
                eventError(template.formatted("\"EventBridgeRule\"",
                        "{" + pattern + ", \"DeadLetterConfig\": {\"Type\": \"SQS\","
                                + " \"QueueLogicalId\": {\"Ref\": \"Q\"}}}")));
        assertEquals("Resource with id [WorkerNightly] is invalid. Missing required property 'Topic'.",
                eventError(template.formatted("\"SNS\"", "{\"FilterPolicy\": {\"x\": [\"y\"]}}")));
    }

    /** The message of the {@code ValidationError} expanding one bad event of {@code Worker} raises. */
    private String eventError(String template) throws Exception {
        AwsException error = assertThrows(AwsException.class,
                () -> processor.expandSamTemplate(objectMapper.readTree(template)));
        assertEquals(400, error.getHttpStatus());
        assertEquals("ValidationError", error.getErrorCode());
        return error.getMessage();
    }

    @Test
    void expandSamTemplate_generatesImplicitApiFromApiEvents() throws Exception {
        // Functions with Api events and no explicit RestApiId must produce a full implicit REST API.
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Globals": { "Api": { "Name": "MyServiceApi" } },
              "Resources": {
                "Fn": {
                  "Type": "AWS::Serverless::Function",
                  "Properties": {
                    "Handler": "bootstrap",
                    "Runtime": "provided.al2023",
                    "InlineCode": "x",
                    "Events": {
                      "Docs":  { "Type": "Api", "Properties": { "Path": "/docs",      "Method": "GET" } },
                      "Proxy": { "Type": "Api", "Properties": { "Path": "/{proxy+}",  "Method": "ANY" } }
                    }
                  }
                }
              }
            }
            """);

        JsonNode resources = processor.expandSamTemplate(template).path("Resources");

        // RestApi created, with the name from Globals.Api
        assertEquals("AWS::ApiGateway::RestApi", resources.path("ServerlessRestApi").path("Type").asString());
        assertEquals("MyServiceApi", resources.path("ServerlessRestApi").path("Properties").path("Name").asString());

        // Deployment + Prod stage
        assertEquals("AWS::ApiGateway::Deployment", resources.path("ServerlessRestApiDeployment").path("Type").asString());
        assertEquals("Prod", resources.path("ServerlessRestApiProdStage").path("Properties").path("StageName").asString());

        // A /docs resource exists, and there is a Method with an AWS_PROXY integration + a Lambda permission
        boolean hasDocsResource = false;
        boolean hasProxyMethod = false;
        boolean hasPermission = false;
        Iterator<Map.Entry<String, JsonNode>> it = resources.properties().iterator();
        while (it.hasNext()) {
            JsonNode n = it.next().getValue();
            String type = n.path("Type").asString();
            if ("AWS::ApiGateway::Resource".equals(type) && "docs".equals(n.path("Properties").path("PathPart").asString())) {
                hasDocsResource = true;
            }
            if ("AWS::ApiGateway::Method".equals(type)
                    && "AWS_PROXY".equals(n.path("Properties").path("Integration").path("Type").asString())) {
                hasProxyMethod = true;
            }
            if ("AWS::Lambda::Permission".equals(type)
                    && "apigateway.amazonaws.com".equals(n.path("Properties").path("Principal").asString())) {
                hasPermission = true;
            }
        }
        assertTrue(hasDocsResource, "expected an API Gateway Resource for /docs");
        assertTrue(hasProxyMethod, "expected an API Gateway Method with AWS_PROXY integration");
        assertTrue(hasPermission, "expected a Lambda permission for apigateway.amazonaws.com");
    }

    @Test
    void expandSamTemplate_implicitApiGlobalRequestAuthorizerWiresMethods() throws Exception {
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Globals": {
                "Api": {
                  "Auth": {
                    "DefaultAuthorizer": "MyAuth",
                    "Authorizers": {
                      "MyAuth": {
                        "FunctionPayloadType": "REQUEST",
                        "FunctionArn": {"Fn::GetAtt": ["AuthFn", "Arn"]},
                        "Identity": {
                          "Headers": ["Authorization", "X-Tenant"],
                          "QueryStrings": ["token"],
                          "ReauthorizeEvery": 60
                        }
                      }
                    }
                  }
                }
              },
              "Resources": {
                "ApiFn": {
                  "Type": "AWS::Serverless::Function",
                  "Properties": {
                    "Handler": "index.handler",
                    "Runtime": "nodejs20.x",
                    "InlineCode": "code",
                    "Events": {
                      "Get": {"Type": "Api", "Properties": {"Path": "/secret", "Method": "GET"}}
                    }
                  }
                },
                "AuthFn": {
                  "Type": "AWS::Serverless::Function",
                  "Properties": {
                    "Handler": "index.handler",
                    "Runtime": "nodejs20.x",
                    "InlineCode": "code"
                  }
                }
              }
            }
            """);

        JsonNode resources = processor.expandSamTemplate(template).path("Resources");

        JsonNode authorizer = resources.properties().iterator().next().getValue();
        for (Iterator<Map.Entry<String, JsonNode>> it = resources.properties().iterator(); it.hasNext();) {
            JsonNode candidate = it.next().getValue();
            if ("AWS::ApiGateway::Authorizer".equals(candidate.path("Type").asString())) {
                authorizer = candidate;
                break;
            }
        }
        assertEquals("REQUEST", authorizer.path("Properties").path("Type").asString());
        assertEquals("MyAuth", authorizer.path("Properties").path("Name").asString());
        assertEquals("method.request.header.Authorization,method.request.header.X-Tenant,"
                        + "method.request.querystring.token",
                authorizer.path("Properties").path("IdentitySource").asString());
        assertEquals(60, authorizer.path("Properties").path("AuthorizerResultTtlInSeconds").asInt());

        boolean customMethod = false;
        boolean authPermission = false;
        for (Iterator<Map.Entry<String, JsonNode>> it = resources.properties().iterator(); it.hasNext();) {
            JsonNode candidate = it.next().getValue();
            if ("AWS::ApiGateway::Method".equals(candidate.path("Type").asString())
                    && "CUSTOM".equals(candidate.path("Properties").path("AuthorizationType").asString())
                    && candidate.path("Properties").path("AuthorizerId").path("Ref").isString()) {
                customMethod = true;
            }
            if ("AWS::Lambda::Permission".equals(candidate.path("Type").asString())
                    && "AuthFn".equals(candidate.path("Properties").path("FunctionName")
                            .path("Fn::GetAtt").path(0).asString())) {
                authPermission = true;
            }
        }
        assertTrue(customMethod, "expected the implicit method to reference the generated authorizer");
        assertTrue(authPermission, "expected SAM to grant API Gateway permission to invoke the authorizer");
    }

    @Test
    void expandSamTemplate_implicitApiCognitoAuthorizerReportsUnsupportedCapability() throws Exception {
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Globals": {"Api": {"Auth": {
                "DefaultAuthorizer": "MyCognitoAuth",
                "Authorizers": {"MyCognitoAuth": {
                  "AuthType": "COGNITO_USER_POOLS",
                  "UserPoolArn": "arn:aws:cognito-idp:us-east-1:000000000000:userpool/us-east-1_example"
                }}
              }}},
              "Resources": {
                "Fn": {"Type": "AWS::Serverless::Function", "Properties": {
                  "Handler": "index.handler", "Runtime": "nodejs20.x", "InlineCode": "code",
                  "Events": {"Get": {"Type": "Api", "Properties": {"Path": "/x", "Method": "GET"}}}
                }}
              }
            }
            """);

        AwsException error = assertThrows(AwsException.class, () -> processor.expandSamTemplate(template));

        assertEquals("ValidationError", error.getErrorCode());
        assertEquals("SAM implicit REST API authorizer MyCognitoAuth configures a Cognito user pool "
                + "authorizer, which Floci does not support for SAM implicit REST APIs yet.", error.getMessage());
        assertFalse(error.getMessage().contains("FunctionPayloadType"));
    }

    @Test
    void expandSamTemplate_implicitApiEventCanOptOutOfGlobalAuthorizer() throws Exception {
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Globals": {"Api": {"Auth": {
                "DefaultAuthorizer": "AWS_IAM"
              }}},
              "Resources": {
                "Fn": {
                  "Type": "AWS::Serverless::Function",
                  "Properties": {
                    "Handler": "index.handler", "Runtime": "nodejs20.x", "InlineCode": "code",
                    "Events": {
                      "Private": {"Type": "Api", "Properties": {"Path": "/private", "Method": "GET"}},
                      "Public": {"Type": "Api", "Properties": {"Path": "/public", "Method": "GET",
                        "Auth": {"Authorizer": "NONE"}}}
                    }
                  }
                }
              }
            }
            """);

        JsonNode resources = processor.expandSamTemplate(template).path("Resources");
        int iam = 0;
        int none = 0;
        for (Iterator<Map.Entry<String, JsonNode>> it = resources.properties().iterator(); it.hasNext();) {
            JsonNode candidate = it.next().getValue();
            if (!"AWS::ApiGateway::Method".equals(candidate.path("Type").asString())) {
                continue;
            }
            String authorizationType = candidate.path("Properties").path("AuthorizationType").asString();
            if ("AWS_IAM".equals(authorizationType)) iam++;
            if ("NONE".equals(authorizationType)) none++;
        }
        assertEquals(1, iam);
        assertEquals(1, none);
    }

    @Test
    void expandSamTemplate_implicitApiSupportsAwsIamAuthorizersShorthand() throws Exception {
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Globals": {"Api": {"Auth": {"Authorizers": "AWS_IAM"}}},
              "Resources": {
                "Fn": {
                  "Type": "AWS::Serverless::Function",
                  "Properties": {
                    "Handler": "index.handler", "Runtime": "nodejs20.x", "InlineCode": "code",
                    "Events": {"Get": {"Type": "Api", "Properties": {"Path": "/x", "Method": "GET"}}}
                  }
                }
              }
            }
            """);

        JsonNode resources = processor.expandSamTemplate(template).path("Resources");
        boolean found = false;
        for (Iterator<Map.Entry<String, JsonNode>> it = resources.properties().iterator(); it.hasNext();) {
            JsonNode candidate = it.next().getValue();
            if ("AWS::ApiGateway::Method".equals(candidate.path("Type").asString())) {
                assertEquals("AWS_IAM", candidate.path("Properties").path("AuthorizationType").asString());
                found = true;
            }
        }
        assertTrue(found);
    }

    @Test
    void expandSamTemplate_requestAuthorizerRequiresIdentity() throws Exception {
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Globals": {"Api": {"Auth": {
                "DefaultAuthorizer": "MyAuth",
                "Authorizers": {"MyAuth": {
                  "FunctionPayloadType": "REQUEST",
                  "FunctionArn": "arn:aws:lambda:us-east-1:000000000000:function:auth"
                }}
              }}},
              "Resources": {
                "Fn": {"Type": "AWS::Serverless::Function", "Properties": {
                  "Handler": "index.handler", "Runtime": "nodejs20.x", "InlineCode": "code",
                  "Events": {"Get": {"Type": "Api", "Properties": {"Path": "/x", "Method": "GET"}}}
                }}
              }
            }
            """);

        AwsException error = assertThrows(AwsException.class, () -> processor.expandSamTemplate(template));
        assertTrue(error.getMessage().contains("Identity"));
    }

    @Test
    void expandSamTemplate_requestAuthorizerRejectsUnsupportedInvokeRole() throws Exception {
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Globals": {"Api": {"Auth": {
                "DefaultAuthorizer": "MyAuth",
                "Authorizers": {"MyAuth": {
                  "FunctionPayloadType": "REQUEST",
                  "FunctionArn": "arn:aws:lambda:us-east-1:000000000000:function:auth",
                  "FunctionInvokeRole": "arn:aws:iam::000000000000:role/auth-invoke",
                  "Identity": {"Headers": ["Authorization"]}
                }}
              }}},
              "Resources": {
                "Fn": {"Type": "AWS::Serverless::Function", "Properties": {
                  "Handler": "index.handler", "Runtime": "nodejs20.x", "InlineCode": "code",
                  "Events": {"Get": {"Type": "Api", "Properties": {"Path": "/x", "Method": "GET"}}}
                }}
              }
            }
            """);

        AwsException error = assertThrows(AwsException.class, () -> processor.expandSamTemplate(template));
        assertTrue(error.getMessage().contains("FunctionInvokeRole"));
    }

    @Test
    void expandSamTemplate_requestAuthorizerRejectsOutOfRangeTtl() throws Exception {
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Globals": {"Api": {"Auth": {
                "DefaultAuthorizer": "MyAuth",
                "Authorizers": {"MyAuth": {
                  "FunctionPayloadType": "REQUEST",
                  "FunctionArn": "arn:aws:lambda:us-east-1:000000000000:function:auth",
                  "Identity": {"Headers": ["Authorization"], "ReauthorizeEvery": 3601}
                }}
              }}},
              "Resources": {
                "Fn": {"Type": "AWS::Serverless::Function", "Properties": {
                  "Handler": "index.handler", "Runtime": "nodejs20.x", "InlineCode": "code",
                  "Events": {"Get": {"Type": "Api", "Properties": {"Path": "/x", "Method": "GET"}}}
                }}
              }
            }
            """);

        AwsException error = assertThrows(AwsException.class, () -> processor.expandSamTemplate(template));
        assertTrue(error.getMessage().contains("ReauthorizeEvery"));
    }

    @Test
    void expandSamTemplate_implicitApiRejectsUnknownDefaultAuthorizer() throws Exception {
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Globals": {"Api": {"Auth": {"DefaultAuthorizer": "Missing"}}},
              "Resources": {
                "Fn": {
                  "Type": "AWS::Serverless::Function",
                  "Properties": {
                    "Handler": "index.handler", "Runtime": "nodejs20.x", "InlineCode": "code",
                    "Events": {"Get": {"Type": "Api", "Properties": {"Path": "/x", "Method": "GET"}}}
                  }
                }
              }
            }
            """);

        AwsException error = assertThrows(AwsException.class, () -> processor.expandSamTemplate(template));
        assertEquals("ValidationError", error.getErrorCode());
        assertTrue(error.getMessage().contains("Missing"));
    }

    @Test
    void expandSamTemplate_explicitServerlessApiAuthFailsInsteadOfBeingDropped() throws Exception {
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Resources": {
                "Api": {
                  "Type": "AWS::Serverless::Api",
                  "Properties": {
                    "StageName": "Prod",
                    "Auth": {"DefaultAuthorizer": "AWS_IAM"}
                  }
                }
              }
            }
            """);

        AwsException error = assertThrows(AwsException.class, () -> processor.expandSamTemplate(template));
        assertEquals("ValidationError", error.getErrorCode());
        assertTrue(error.getMessage().contains("Auth"));
    }

    @Test
    void expandSamTemplate_dedupesDuplicateApiRoutes() throws Exception {
        // Two events resolving to the same (path, method) must collapse to a single API Gateway Method.
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Resources": {
                "Fn": {
                  "Type": "AWS::Serverless::Function",
                  "Properties": {
                    "Handler": "bootstrap",
                    "Runtime": "provided.al2023",
                    "InlineCode": "x",
                    "Events": {
                      "A": { "Type": "Api", "Properties": { "Path": "/docs", "Method": "GET" } },
                      "B": { "Type": "Api", "Properties": { "Path": "/docs", "Method": "GET" } }
                    }
                  }
                }
              }
            }
            """);

        JsonNode resources = processor.expandSamTemplate(template).path("Resources");
        int methods = 0;
        Iterator<Map.Entry<String, JsonNode>> it = resources.properties().iterator();
        while (it.hasNext()) {
            if ("AWS::ApiGateway::Method".equals(it.next().getValue().path("Type").asString())) {
                methods++;
            }
        }
        assertEquals(1, methods, "duplicate (path, method) routes must collapse to a single Method");
    }

    @Test
    void expandSamTemplate_skipsApiRouteWithNonLiteralPath() throws Exception {
        // A Path given as an intrinsic (Ref/Fn::Sub) can't be turned into a literal API Gateway
        // resource path, so the route must be skipped rather than registered as the API root.
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Resources": {
                "Fn": {
                  "Type": "AWS::Serverless::Function",
                  "Properties": {
                    "Handler": "bootstrap",
                    "Runtime": "provided.al2023",
                    "InlineCode": "x",
                    "Events": {
                      "A": { "Type": "Api", "Properties": { "Path": { "Ref": "SomePath" }, "Method": "GET" } }
                    }
                  }
                }
              }
            }
            """);

        JsonNode resources = processor.expandSamTemplate(template).path("Resources");
        int methods = 0;
        Iterator<Map.Entry<String, JsonNode>> it = resources.properties().iterator();
        while (it.hasNext()) {
            if ("AWS::ApiGateway::Method".equals(it.next().getValue().path("Type").asString())) {
                methods++;
            }
        }
        assertEquals(0, methods, "a route with a non-literal Path must not be registered");
    }

    @Test
    void expandSamTemplate_appliesGlobalsFunctionToFunction() throws Exception {
        // Handler/Runtime defined only in Globals.Function (common SAM pattern, e.g. Go provided.al2023)
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Globals": {
                "Function": {
                  "Handler": "bootstrap",
                  "Runtime": "provided.al2023"
                }
              },
              "Resources": {
                "MyFunc": {
                  "Type": "AWS::Serverless::Function",
                  "Properties": {
                    "InlineCode": "bootstrap"
                  }
                }
              }
            }
            """);

        JsonNode expanded = processor.expandSamTemplate(template);

        // Globals is a SAM-only section and must be stripped from the emitted CFN template
        assertTrue(expanded.path("Globals").isMissingNode());

        JsonNode lambdaProps = expanded.path("Resources").path("MyFunc").path("Properties");
        assertEquals("AWS::Lambda::Function",
                expanded.path("Resources").path("MyFunc").path("Type").asString());
        // Handler/Runtime from Globals must be propagated onto the generated function
        assertEquals("bootstrap", lambdaProps.path("Handler").asString());
        assertEquals("provided.al2023", lambdaProps.path("Runtime").asString());
    }

    @Test
    void expandSamTemplate_functionPropertiesOverrideGlobals() throws Exception {
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Globals": {
                "Function": {
                  "Handler": "bootstrap",
                  "Runtime": "provided.al2023",
                  "Timeout": 3
                }
              },
              "Resources": {
                "MyFunc": {
                  "Type": "AWS::Serverless::Function",
                  "Properties": {
                    "Runtime": "nodejs20.x",
                    "Handler": "index.handler",
                    "InlineCode": "exports.handler = async () => ({});"
                  }
                }
              }
            }
            """);

        JsonNode lambdaProps = processor.expandSamTemplate(template)
                .path("Resources").path("MyFunc").path("Properties");

        // Function-level values win; Globals-only values still apply
        assertEquals("index.handler", lambdaProps.path("Handler").asString());
        assertEquals("nodejs20.x", lambdaProps.path("Runtime").asString());
        assertEquals(3, lambdaProps.path("Timeout").asInt());
    }

    @Test
    void expandSamTemplate_prependsGlobalFunctionLayers() throws Exception {
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Globals": {"Function": {"Layers": ["arn:aws:lambda:us-east-1:123456789012:layer:shared:1"]}},
              "Resources": {
                "MyFunc": {
                  "Type": "AWS::Serverless::Function",
                  "Properties": {
                    "Runtime": "nodejs20.x",
                    "Handler": "index.handler",
                    "InlineCode": "exports.handler = async () => ({});",
                    "Layers": ["arn:aws:lambda:us-east-1:123456789012:layer:local:1"]
                  }
                }
              }
            }
            """);

        JsonNode layers = processor.expandSamTemplate(template)
                .path("Resources").path("MyFunc").path("Properties").path("Layers");
        assertEquals(2, layers.size());
        assertEquals("arn:aws:lambda:us-east-1:123456789012:layer:shared:1", layers.get(0).asString());
        assertEquals("arn:aws:lambda:us-east-1:123456789012:layer:local:1", layers.get(1).asString());
    }

    @Test
    void expandSamTemplate_functionArchitecturesReplaceGlobals() throws Exception {
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Globals": {"Function": {"Architectures": ["x86_64"]}},
              "Resources": {"MyFunc": {
                "Type": "AWS::Serverless::Function",
                "Properties": {
                  "Runtime": "nodejs20.x",
                  "Handler": "index.handler",
                  "InlineCode": "exports.handler = async () => ({});",
                  "Architectures": ["arm64"]
                }
              }, "InheritedFunc": {
                "Type": "AWS::Serverless::Function",
                "Properties": {
                  "Runtime": "nodejs20.x",
                  "Handler": "index.handler",
                  "InlineCode": "exports.handler = async () => ({});"
                }
              }}
            }
            """);

        JsonNode expanded = processor.expandSamTemplate(template);
        JsonNode architectures = expanded
                .path("Resources").path("MyFunc").path("Properties").path("Architectures");
        assertEquals(objectMapper.readTree("[\"arm64\"]"), architectures);
        JsonNode inheritedArchitectures = expanded
                .path("Resources").path("InheritedFunc").path("Properties").path("Architectures");
        assertEquals(objectMapper.readTree("[\"x86_64\"]"), inheritedArchitectures);
    }

    @Test
    void expandSamTemplate_mergesNestedMapsFromGlobals() throws Exception {
        // Environment.Variables must merge key-wise: globals-only keys preserved, function keys win on clash
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Globals": {
                "Function": {
                  "Handler": "bootstrap",
                  "Runtime": "provided.al2023",
                  "Environment": { "Variables": { "GLOBAL_VAR": "g", "SHARED": "from-globals" } }
                }
              },
              "Resources": {
                "MyFunc": {
                  "Type": "AWS::Serverless::Function",
                  "Properties": {
                    "InlineCode": "bootstrap",
                    "Environment": { "Variables": { "LOCAL_VAR": "l", "SHARED": "from-function" } }
                  }
                }
              }
            }
            """);

        JsonNode vars = processor.expandSamTemplate(template)
                .path("Resources").path("MyFunc").path("Properties")
                .path("Environment").path("Variables");

        assertEquals("g", vars.path("GLOBAL_VAR").asString());          // globals-only key preserved
        assertEquals("l", vars.path("LOCAL_VAR").asString());           // function-only key added
        assertEquals("from-function", vars.path("SHARED").asString());  // clash resolved in favor of function
    }

    @Test
    void expandSamTemplate_replacesIntrinsicValuesWithinGlobalsMaps() throws Exception {
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Globals": {"Function": {"Environment": {"Variables": {
                "GLOBAL": "global",
                "URL": {"Fn::Join": ["", ["https://global.example", "/old"]]},
                "SCALAR": {"Fn::Sub": "global-${AWS::Region}"},
                "REFERENCE": {"Ref": "GlobalParam"}
              }}}},
              "Resources": {"MyFunc": {
                "Type": "AWS::Serverless::Function",
                "Properties": {
                  "Runtime": "nodejs20.x",
                  "Handler": "index.handler",
                  "InlineCode": "exports.handler = async () => ({});",
                  "Environment": {"Variables": {
                    "LOCAL": "local",
                    "URL": {"Fn::Join": ["", ["https://local.example", "/v1"]]},
                    "SCALAR": {"Fn::Base64": "local"},
                    "REFERENCE": {"Fn::Sub": "local-${AWS::Region}"}
                  }}
                }
              }}
            }
            """);

        JsonNode variables = processor.expandSamTemplate(template)
                .path("Resources").path("MyFunc").path("Properties")
                .path("Environment").path("Variables");
        assertEquals("global", variables.path("GLOBAL").asString());
        assertEquals("local", variables.path("LOCAL").asString());
        assertEquals(objectMapper.readTree("""
                {"Fn::Join": ["", ["https://local.example", "/v1"]]}
                """), variables.path("URL"));
        assertEquals(objectMapper.readTree("""
                {"Fn::Base64": "local"}
                """), variables.path("SCALAR"));
        assertEquals(objectMapper.readTree("""
                {"Fn::Sub": "local-${AWS::Region}"}
                """), variables.path("REFERENCE"));
    }

    @Test
    void expandSamTemplate_stripsGlobalsWhenResourcesAbsent() throws Exception {
        // SAM-only Globals must be stripped even on the early return (no/!object Resources)
        JsonNode template = objectMapper.readTree("""
            {"Transform": "AWS::Serverless-2016-10-31", "Globals": {"Function": {"Runtime": "provided.al2023"}}}
            """);

        JsonNode expanded = processor.expandSamTemplate(template);

        assertTrue(expanded.path("Transform").isMissingNode());
        assertTrue(expanded.path("Globals").isMissingNode());
    }
    @Test
    void expandSamTemplate_httpApiPreservesDefinitionBodyAsRoutes() throws Exception {
        // Regression for #1956: a route-bearing HttpApi carries its routes in the inline
        // OpenAPI DefinitionBody, which must survive as the ApiGatewayV2::Api Body — otherwise
        // the API expands with no routes.
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Resources": {
                "MyHttpApi": {
                  "Type": "AWS::Serverless::HttpApi",
                  "Properties": {
                    "DefinitionBody": {
                      "openapi": "3.0.1",
                      "paths": {
                        "/hello": { "get": { "x-amazon-apigateway-integration": { "type": "aws_proxy" } } }
                      }
                    }
                  }
                }
              }
            }
            """);

        JsonNode resources = processor.expandSamTemplate(template).path("Resources");

        JsonNode api = resources.path("MyHttpApi");
        assertEquals("AWS::ApiGatewayV2::Api", api.path("Type").asString());
        JsonNode body = api.path("Properties").path("Body");
        assertFalse(body.isMissingNode(), "DefinitionBody must be preserved as the API Body");
        assertEquals("3.0.1", body.path("openapi").asString());
        assertTrue(body.path("paths").has("/hello"), "route definitions must survive the transform");
    }

    @Test
    void expandSamTemplate_httpApiEventMergesIntoMatchingDefinitionBodyOperation() throws Exception {
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Resources": {
                "MyHttpApi": {
                  "Type": "AWS::Serverless::HttpApi",
                  "Properties": {
                    "Auth": {
                      "DefaultAuthorizer": "JwtAuth",
                      "Authorizers": {
                        "JwtAuth": {
                          "IdentitySource": "$request.header.Authorization",
                          "AuthorizationScopes": ["read:items"],
                          "JwtConfiguration": {
                            "Issuer": "https://issuer.example.com",
                            "Audience": ["items-client"]
                          }
                        }
                      }
                    },
                    "DefinitionBody": {
                      "openapi": "3.0.1",
                      "paths": {
                        "/items": {
                          "get": {
                            "security": [],
                            "responses": { "200": { "description": "ok" } }
                          }
                        }
                      }
                    }
                  }
                },
                "MyFunction": {
                  "Type": "AWS::Serverless::Function",
                  "Properties": {
                    "Runtime": "python3.12",
                    "Handler": "index.handler",
                    "InlineCode": "def handler(e,c): return {}",
                    "Events": {
                      "Api": {
                        "Type": "HttpApi",
                        "Properties": {
                          "ApiId": { "Ref": "MyHttpApi" },
                          "Path": "/items",
                          "Method": "GET"
                        }
                      }
                    }
                  }
                }
              }
            }
            """);

        JsonNode resources = processor.expandSamTemplate(template).path("Resources");
        JsonNode operation = resources.path("MyHttpApi").path("Properties").path("Body")
                .path("paths").path("/items").path("get");
        JsonNode integration = operation.path("x-amazon-apigateway-integration");
        JsonNode authorizer = resources.path("MyHttpApi").path("Properties").path("Body")
                .path("components").path("securitySchemes").path("JwtAuth");

        assertEquals("ok", operation.path("responses").path("200").path("description").asString());
        assertEquals("aws_proxy", integration.path("type").asString());
        assertEquals("POST", integration.path("httpMethod").asString());
        assertEquals("2.0", integration.path("payloadFormatVersion").asString());
        assertEquals("MyFunction", integration.path("uri").path("Fn::Sub").path(1)
                .path("FnArn").path("Fn::GetAtt").path(0).asString());
        assertEquals("oauth2", authorizer.path("type").asString());
        assertEquals("jwt", authorizer.path("x-amazon-apigateway-authorizer").path("type").asString());
        assertEquals("$request.header.Authorization", authorizer.path("x-amazon-apigateway-authorizer")
                .path("identitySource").path(0).asString());
        assertEquals("https://issuer.example.com", authorizer.path("x-amazon-apigateway-authorizer")
                .path("jwtConfiguration").path("issuer").asString());
        assertEquals("items-client", authorizer.path("x-amazon-apigateway-authorizer")
                .path("jwtConfiguration").path("audience").path(0).asString());
        assertEquals("read:items", operation.path("security").path(0).path("JwtAuth").path(0).asString());

        int routeResources = 0;
        int integrationResources = 0;
        int permissionResources = 0;
        Iterator<JsonNode> definitions = resources.values().iterator();
        while (definitions.hasNext()) {
            String type = definitions.next().path("Type").asString();
            routeResources += "AWS::ApiGatewayV2::Route".equals(type) ? 1 : 0;
            integrationResources += "AWS::ApiGatewayV2::Integration".equals(type) ? 1 : 0;
            permissionResources += "AWS::Lambda::Permission".equals(type) ? 1 : 0;
        }
        assertEquals(0, routeResources, "matching body operations must not emit a duplicate route resource");
        assertEquals(0, integrationResources, "the body owns the merged integration");
        assertEquals(1, permissionResources, "API Gateway still needs permission to invoke the function");
    }

    @Test
    void expandSamTemplate_matchingHttpApiEventCanOptOutOfDefaultAuthorizer() throws Exception {
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Resources": {
                "HttpApi": {
                  "Type": "AWS::Serverless::HttpApi",
                  "Properties": {
                    "Auth": {
                      "DefaultAuthorizer": "JwtAuth",
                      "Authorizers": {
                        "JwtAuth": {
                          "IdentitySource": ["$request.header.Authorization"],
                          "JwtConfiguration": {
                            "issuer": "https://issuer.example.com",
                            "audience": ["client-id"]
                          }
                        }
                      }
                    },
                    "DefinitionBody": {
                      "openapi": "3.0.1",
                      "paths": { "/public": { "get": {} } }
                    }
                  }
                },
                "Handler": {
                  "Type": "AWS::Serverless::Function",
                  "Properties": {
                    "Runtime": "python3.12",
                    "Handler": "index.handler",
                    "InlineCode": "def handler(e,c): return {}",
                    "Events": {
                      "Public": {
                        "Type": "HttpApi",
                        "Properties": {
                          "ApiId": { "Ref": "HttpApi" },
                          "Path": "/public",
                          "Method": "GET",
                          "Auth": { "Authorizer": "NONE" }
                        }
                      }
                    }
                  }
                }
              }
            }
            """);

        JsonNode operation = processor.expandSamTemplate(template).path("Resources")
                .path("HttpApi").path("Properties").path("Body")
                .path("paths").path("/public").path("get");

        assertTrue(operation.path("security").isArray());
        assertTrue(operation.path("security").isEmpty(),
                "Authorizer NONE must override the API's default authorizer");
        assertTrue(operation.path("x-amazon-apigateway-integration").isObject());
    }

    @Test
    void expandSamTemplate_httpApiMapsDefinitionUriToBodyS3Location() throws Exception {
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Resources": {
                "MyHttpApi": {
                  "Type": "AWS::Serverless::HttpApi",
                  "Properties": { "DefinitionUri": "s3://api-specs/openapi.yaml" }
                }
              }
            }
            """);

        JsonNode properties = processor.expandSamTemplate(template)
                .path("Resources").path("MyHttpApi").path("Properties");

        assertTrue(properties.path("Body").isMissingNode(), "DefinitionUri must not become an inline Body");
        assertEquals("api-specs", properties.path("BodyS3Location").path("Bucket").asString());
        assertEquals("openapi.yaml", properties.path("BodyS3Location").path("Key").asString());
    }

    @Test
    void expandSamTemplate_httpApiMapsVersionedDefinitionUriToBodyS3LocationWithVersion() throws Exception {
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Resources": {
                "MyHttpApi": {
                  "Type": "AWS::Serverless::HttpApi",
                  "Properties": { "DefinitionUri": "s3://api-specs/openapi.yaml?versionId=abc123" }
                }
              }
            }
            """);

        JsonNode bodyS3Location = processor.expandSamTemplate(template)
                .path("Resources").path("MyHttpApi").path("Properties").path("BodyS3Location");

        // samUriToS3Location is shared with expandServerlessStateMachine (see its javadoc); a
        // versioned DefinitionUri must carry Version through on the HttpApi arm the same way.
        assertEquals("api-specs", bodyS3Location.path("Bucket").asString());
        assertEquals("openapi.yaml", bodyS3Location.path("Key").asString());
        assertEquals("abc123", bodyS3Location.path("Version").asString());
    }

    @Test
    void expandSamTemplate_httpApiWithIntrinsicDefinitionUriIsRejected() throws Exception {
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Resources": {
                "MyHttpApi": {
                  "Type": "AWS::Serverless::HttpApi",
                  "Properties": {
                    "DefinitionUri": { "Fn::Sub": "s3://${SpecBucket}/openapi.yaml" }
                  }
                }
              }
            }
            """);

        AwsException exception = assertThrows(AwsException.class,
                () -> processor.expandSamTemplate(template));

        // Measured against real AWS, us-east-1, create-change-set: an HttpApi DefinitionUri that
        // never resolves to a literal Bucket/Key is rejected with the same object-form wording as
        // the equivalent StateMachine case, not preserved unresolved for the ApiGatewayV2
        // provisioner to import as a BodyS3Location it cannot use.
        assertEquals("ValidationError", exception.getErrorCode());
        assertEquals("Resource with id [MyHttpApi] is invalid. 'DefinitionUri' requires "
                        + "Bucket and Key properties to be specified.",
                exception.getMessage());
    }

    @Test
    void expandSamTemplate_httpApiWithObjectDefinitionUriMissingKeyIsRejected() throws Exception {
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Resources": {
                "MyHttpApi": {
                  "Type": "AWS::Serverless::HttpApi",
                  "Properties": {
                    "DefinitionUri": { "Bucket": "api-specs" }
                  }
                }
              }
            }
            """);

        AwsException exception = assertThrows(AwsException.class,
                () -> processor.expandSamTemplate(template));

        // A Bucket-only DefinitionUri on an HttpApi must not fall through to BodyS3Location: the
        // native ApiGatewayV2 provisioner cannot import a location with no Key, so this is
        // rejected here instead of surfacing later as a provisioner-side error.
        assertEquals("ValidationError", exception.getErrorCode());
        assertEquals("Resource with id [MyHttpApi] is invalid. 'DefinitionUri' requires "
                        + "Bucket and Key properties to be specified.",
                exception.getMessage());
    }

    @Test
    void expandSamTemplate_httpApiWithArrayDefinitionUriIsRejected() throws Exception {
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Resources": {
                "MyHttpApi": {
                  "Type": "AWS::Serverless::HttpApi",
                  "Properties": {
                    "DefinitionUri": ["s3://api-specs/openapi.yaml"]
                  }
                }
              }
            }
            """);

        AwsException exception = assertThrows(AwsException.class,
                () -> processor.expandSamTemplate(template));

        // Measured against real AWS, us-east-1, create-change-set: an array DefinitionUri on an
        // HttpApi fails with the same third wording as the StateMachine case below, not silently
        // with no Body and no BodyS3Location.
        assertEquals("ValidationError", exception.getErrorCode());
        assertEquals("Resource with id [MyHttpApi] is invalid. Type of property "
                        + "'DefinitionUri' is invalid.",
                exception.getMessage());
    }

    @Test
    void expandSamTemplate_httpApiWithBothDefinitionBodyAndDefinitionUriIsRejected() throws Exception {
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Resources": {
                "MyHttpApi": {
                  "Type": "AWS::Serverless::HttpApi",
                  "Properties": {
                    "DefinitionBody": { "openapi": "3.0.1", "paths": {} },
                    "DefinitionUri": "s3://api-specs/openapi.yaml"
                  }
                }
              }
            }
            """);

        AwsException exception = assertThrows(AwsException.class,
                () -> processor.expandSamTemplate(template));

        // Measured against real AWS, us-east-1, create-change-set: an HttpApi declaring both
        // DefinitionBody and DefinitionUri is rejected, DefinitionUri named first, the reverse
        // order from the equivalent StateMachine message below. floci must not silently prefer
        // DefinitionBody and emit Body with no error.
        assertEquals("ValidationError", exception.getErrorCode());
        assertEquals("Resource with id [MyHttpApi] is invalid. Specify either 'DefinitionUri' "
                        + "or 'DefinitionBody' property and not both.",
                exception.getMessage());
    }

    @Test
    void expandSamTemplate_httpApiWithLocalDefinitionUriIsRejected() throws Exception {
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Resources": {
                "MyHttpApi": {
                  "Type": "AWS::Serverless::HttpApi",
                  "Properties": {
                    "DefinitionUri": "./openapi.yaml"
                  }
                }
              }
            }
            """);

        AwsException exception = assertThrows(AwsException.class,
                () -> processor.expandSamTemplate(template));

        // Measured against real AWS, us-east-1, create-change-set: a local-path DefinitionUri
        // (the shape an unpackaged `sam` template carries) is rejected with the same string-form
        // wording the StateMachine arm already carries, not silently accepted with no Body and
        // no BodyS3Location.
        assertEquals("ValidationError", exception.getErrorCode());
        assertEquals("Resource with id [MyHttpApi] is invalid. 'DefinitionUri' is not a valid S3 "
                        + "Uri of the form 's3://bucket/key' with optional versionId query "
                        + "parameter.",
                exception.getMessage());
    }

    @Test
    void expandSamTemplate_stateMachineBecomesStepFunctionsStateMachine() throws Exception {
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Resources": {
                "OrdersStateMachine": {
                  "Type": "AWS::Serverless::StateMachine",
                  "Properties": {
                    "Name": "orders-sm",
                    "Type": "EXPRESS",
                    "Role": "arn:aws:iam::000000000000:role/orders-sfn-role",
                    "DefinitionUri": "s3://asl-definitions/orders.asl.json",
                    "DefinitionSubstitutions": { "OrdersTable": "orders" },
                    "Tracing": { "Enabled": true },
                    "Logging": {
                      "Level": "ALL",
                      "IncludeExecutionData": true,
                      "Destinations": [
                        { "CloudWatchLogsLogGroup": { "LogGroupArn": "arn:aws:logs:us-east-1:000000000000:log-group:/orders:*" } }
                      ]
                    },
                    "Tags": { "team": "orders" }
                  }
                }
              }
            }
            """);

        JsonNode resources = processor.expandSamTemplate(template).path("Resources");

        assertFalse(resources.path("OrdersStateMachine").isMissingNode(),
                "SAM StateMachine must survive the transform under the same logical id, not vanish");
        JsonNode machine = resources.path("OrdersStateMachine");
        assertEquals("AWS::StepFunctions::StateMachine", machine.path("Type").asString());
        JsonNode props = machine.path("Properties");
        assertEquals("orders-sm", props.path("StateMachineName").asString());
        assertEquals("EXPRESS", props.path("StateMachineType").asString());
        assertEquals("arn:aws:iam::000000000000:role/orders-sfn-role", props.path("RoleArn").asString());
        assertEquals("asl-definitions", props.path("DefinitionS3Location").path("Bucket").asString());
        assertEquals("orders.asl.json", props.path("DefinitionS3Location").path("Key").asString());
        assertEquals("orders", props.path("DefinitionSubstitutions").path("OrdersTable").asString());
        assertTrue(props.path("TracingConfiguration").path("Enabled").asBoolean());
        assertEquals("ALL", props.path("LoggingConfiguration").path("Level").asString());

        JsonNode tags = props.path("Tags");
        assertTrue(tags.isArray(), "SAM's Tags map must become the native list-of-{Key,Value} shape");
        assertEquals(2, tags.size());
        assertEquals("stateMachine:createdBy", tags.get(0).path("Key").asString());
        assertEquals("SAM", tags.get(0).path("Value").asString());
        assertEquals("team", tags.get(1).path("Key").asString());
        assertEquals("orders", tags.get(1).path("Value").asString());
    }

    @Test
    void expandSamTemplate_stateMachineWithLocalDefinitionUriIsRejected() throws Exception {
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Resources": {
                "OrdersStateMachine": {
                  "Type": "AWS::Serverless::StateMachine",
                  "Properties": {
                    "Name": "orders-sm",
                    "Role": "arn:aws:iam::000000000000:role/orders-sfn-role",
                    "DefinitionUri": "./src/stepFunctions/orders.asl.json"
                  }
                }
              }
            }
            """);

        AwsException exception = assertThrows(AwsException.class,
                () -> processor.expandSamTemplate(template));

        // Measured against real AWS, us-east-1, create-change-set does not
        // reject the API call: it creates the change set and marks it FAILED with this exact
        // sentence in StatusReason. The message is asserted as a literal, not a substring, so an
        // invented wording can no longer pass this test.
        assertEquals("ValidationError", exception.getErrorCode());
        assertEquals("Resource with id [OrdersStateMachine] is invalid. 'DefinitionUri' is not a "
                        + "valid S3 Uri of the form 's3://bucket/key' with optional versionId "
                        + "query parameter.",
                exception.getMessage());
    }

    @Test
    void expandSamTemplate_stateMachineWithQuestionMarkInKeyIsAccepted() throws Exception {
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Resources": {
                "OrdersStateMachine": {
                  "Type": "AWS::Serverless::StateMachine",
                  "Properties": {
                    "Role": "arn:aws:iam::000000000000:role/orders-sfn-role",
                    "DefinitionUri": "s3://asl-definitions/orders.asl.json?foo=1"
                  }
                }
              }
            }
            """);

        JsonNode location = processor.expandSamTemplate(template)
                .path("Resources").path("OrdersStateMachine").path("Properties").path("DefinitionS3Location");

        // S3 permits a literal '?' in a key; only a trailing '?versionId=' is a query separator,
        // so a key carrying an unrelated query string must still match, keeping the '?' in Key.
        assertEquals("asl-definitions", location.path("Bucket").asString());
        assertEquals("orders.asl.json?foo=1", location.path("Key").asString(),
                "a '?' not followed by 'versionId=' belongs to the key, not a stripped query string");
        assertTrue(location.path("Version").isMissingNode(), "no versionId means no Version field");
    }

    @Test
    void expandSamTemplate_stateMachineWithS3UriMissingKeyIsRejected() throws Exception {
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Resources": {
                "OrdersStateMachine": {
                  "Type": "AWS::Serverless::StateMachine",
                  "Properties": {
                    "Role": "arn:aws:iam::000000000000:role/orders-sfn-role",
                    "DefinitionUri": "s3://asl-definitions"
                  }
                }
              }
            }
            """);

        AwsException exception = assertThrows(AwsException.class,
                () -> processor.expandSamTemplate(template));

        // A bucket-only DefinitionUri fails the same 's3://bucket/key' shape check as a local
        // path; the two must not be told apart into different messages, and the failure must
        // surface here rather than downstream from the provisioner's generic "Specify exactly
        // one of Definition, DefinitionString, or DefinitionS3Location", which names neither the
        // logical id nor DefinitionUri nor the value.
        assertEquals("ValidationError", exception.getErrorCode());
        assertEquals("Resource with id [OrdersStateMachine] is invalid. 'DefinitionUri' is not a "
                        + "valid S3 Uri of the form 's3://bucket/key' with optional versionId "
                        + "query parameter.",
                exception.getMessage());
    }

    @Test
    void expandSamTemplate_stateMachineWithIntrinsicDefinitionUriIsRejected() throws Exception {
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Resources": {
                "OrdersStateMachine": {
                  "Type": "AWS::Serverless::StateMachine",
                  "Properties": {
                    "Role": "arn:aws:iam::000000000000:role/orders-sfn-role",
                    "DefinitionUri": { "Fn::Sub": "s3://${SpecBucket}/orders.asl.json" }
                  }
                }
              }
            }
            """);

        AwsException exception = assertThrows(AwsException.class,
                () -> processor.expandSamTemplate(template));

        // Measured against real AWS, us-east-1, create-change-set: an intrinsic DefinitionUri
        // (no literal Bucket/Key) fails the SAM transform with the object-form wording, distinct
        // from the string-form wording the local-path and bucket-only cases above carry.
        assertEquals("ValidationError", exception.getErrorCode());
        assertEquals("Resource with id [OrdersStateMachine] is invalid. 'DefinitionUri' requires "
                        + "Bucket and Key properties to be specified.",
                exception.getMessage());
    }

    @Test
    void expandSamTemplate_stateMachineWithObjectDefinitionUriMissingKeyIsRejected() throws Exception {
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Resources": {
                "OrdersStateMachine": {
                  "Type": "AWS::Serverless::StateMachine",
                  "Properties": {
                    "Role": "arn:aws:iam::000000000000:role/orders-sfn-role",
                    "DefinitionUri": { "Bucket": "asl-definitions" }
                  }
                }
              }
            }
            """);

        AwsException exception = assertThrows(AwsException.class,
                () -> processor.expandSamTemplate(template));

        // An object DefinitionUri that names Bucket but not Key must be rejected the same way as
        // one that names neither: only a Bucket-and-Key pair resolves to a location the native
        // DefinitionS3Location property accepts.
        assertEquals("ValidationError", exception.getErrorCode());
        assertEquals("Resource with id [OrdersStateMachine] is invalid. 'DefinitionUri' requires "
                        + "Bucket and Key properties to be specified.",
                exception.getMessage());
    }

    @Test
    void expandSamTemplate_stateMachineWithNullKeyDefinitionUriIsRejected() throws Exception {
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Resources": {
                "OrdersStateMachine": {
                  "Type": "AWS::Serverless::StateMachine",
                  "Properties": {
                    "Role": "arn:aws:iam::000000000000:role/orders-sfn-role",
                    "DefinitionUri": { "Bucket": "asl-definitions", "Key": null }
                  }
                }
              }
            }
            """);

        AwsException exception = assertThrows(AwsException.class,
                () -> processor.expandSamTemplate(template));

        // YAML `Key:` with no value (and JSON's explicit null) parses to a NullNode. Jackson's
        // has("Key") returns true for a null-valued field, so the guard must check the resolved
        // location actually carries a Key value, not merely that the field is present.
        assertEquals("ValidationError", exception.getErrorCode());
        assertEquals("Resource with id [OrdersStateMachine] is invalid. 'DefinitionUri' requires "
                        + "Bucket and Key properties to be specified.",
                exception.getMessage());
    }

    @Test
    void expandSamTemplate_stateMachineWithArrayDefinitionUriIsRejected() throws Exception {
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Resources": {
                "OrdersStateMachine": {
                  "Type": "AWS::Serverless::StateMachine",
                  "Properties": {
                    "Role": "arn:aws:iam::000000000000:role/orders-sfn-role",
                    "DefinitionUri": ["s3://asl-definitions/orders.asl.json"]
                  }
                }
              }
            }
            """);

        AwsException exception = assertThrows(AwsException.class,
                () -> processor.expandSamTemplate(template));

        // Measured against real AWS, us-east-1, create-change-set: a DefinitionUri of any JSON
        // type other than string or object (array, number, boolean) fails with this third
        // wording, distinct from both the string-form and object-form messages above.
        assertEquals("ValidationError", exception.getErrorCode());
        assertEquals("Resource with id [OrdersStateMachine] is invalid. Type of property "
                        + "'DefinitionUri' is invalid.",
                exception.getMessage());
    }

    @Test
    void expandSamTemplate_stateMachineWithVersionedDefinitionUriSplitsVersion() throws Exception {
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Resources": {
                "OrdersStateMachine": {
                  "Type": "AWS::Serverless::StateMachine",
                  "Properties": {
                    "Role": "arn:aws:iam::000000000000:role/orders-sfn-role",
                    "DefinitionUri": "s3://asl-definitions/orders.asl.json?versionId=abc123"
                  }
                }
              }
            }
            """);

        JsonNode location = processor.expandSamTemplate(template)
                .path("Resources").path("OrdersStateMachine").path("Properties").path("DefinitionS3Location");

        // Measured against real AWS, us-east-1: a versioned DefinitionUri splits into a
        // third field rather than folding the query string into Key:
        // {"Bucket": "...", "Key": "...", "Version": "abc123"}.
        assertEquals("asl-definitions", location.path("Bucket").asString());
        assertEquals("orders.asl.json", location.path("Key").asString(),
                "the '?versionId=...' query string must not be folded into Key");
        assertEquals("abc123", location.path("Version").asString());
    }

    @Test
    void expandSamTemplate_stateMachinePreservesMetadataAndDependsOn() throws Exception {
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Resources": {
                "OrdersRole": {
                  "Type": "AWS::IAM::Role",
                  "Properties": {}
                },
                "OrdersStateMachine": {
                  "Type": "AWS::Serverless::StateMachine",
                  "Metadata": { "SamResourceId": "OrdersStateMachine" },
                  "DependsOn": "OrdersRole",
                  "Properties": {
                    "Role": "arn:aws:iam::000000000000:role/orders-sfn-role",
                    "DefinitionUri": "s3://asl-definitions/orders.asl.json"
                  }
                }
              }
            }
            """);

        JsonNode machine = processor.expandSamTemplate(template).path("Resources").path("OrdersStateMachine");

        // Measured against real AWS, us-east-1: Metadata carries through on 67 of 67 deployed
        // state machines. CloudFormation, not SAM, writes it into the Processed template, so any
        // sibling of Type/Properties on the SAM resource node must survive the same way. This
        // measurement covers Metadata only; DependsOn survival is asserted below as the same
        // generic sibling-copy behaviour, not as a separately measured claim.
        assertEquals("OrdersStateMachine", machine.path("Metadata").path("SamResourceId").asString(),
                "Metadata must survive the transform with its literal value");
        assertEquals("OrdersRole", machine.path("DependsOn").asString(),
                "a declared DependsOn must survive the transform");
    }

    @Test
    void expandSamTemplate_stateMachinePreservesIntrinsicNameAndRole() throws Exception {
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Resources": {
                "OrdersRole": {
                  "Type": "AWS::IAM::Role",
                  "Properties": {}
                },
                "OrdersStateMachine": {
                  "Type": "AWS::Serverless::StateMachine",
                  "Properties": {
                    "Name": { "Fn::Sub": "${Environment}-orders-sm" },
                    "Role": { "Fn::GetAtt": ["OrdersRole", "Arn"] },
                    "DefinitionUri": "s3://asl-definitions/orders.asl.json"
                  }
                }
              }
            }
            """);

        JsonNode props = processor.expandSamTemplate(template)
                .path("Resources").path("OrdersStateMachine").path("Properties");

        // copyRenamed must deep-copy the node, never read it with asText(): asText() on an object
        // node silently returns "", which would collapse RoleArn/StateMachineName to an empty
        // string instead of failing loudly.
        assertTrue(props.path("StateMachineName").isObject(),
                "an intrinsic Name must survive as an object, not be stringified");
        assertEquals("${Environment}-orders-sm", props.path("StateMachineName").path("Fn::Sub").asString());
        assertTrue(props.path("RoleArn").isObject(),
                "an intrinsic Role must survive as an object, not be stringified");
        JsonNode getAtt = props.path("RoleArn").path("Fn::GetAtt");
        assertEquals("OrdersRole", getAtt.get(0).asString());
        assertEquals("Arn", getAtt.get(1).asString());
    }

    @Test
    void expandSamTemplate_stateMachineWithEmptyTagMapEmitsOnlyTheSamTag() throws Exception {
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Resources": {
                "OrdersStateMachine": {
                  "Type": "AWS::Serverless::StateMachine",
                  "Properties": {
                    "Role": "arn:aws:iam::000000000000:role/orders-sfn-role",
                    "DefinitionUri": "s3://asl-definitions/orders.asl.json",
                    "Tags": {}
                  }
                }
              }
            }
            """);

        JsonNode tags = processor.expandSamTemplate(template)
                .path("Resources").path("OrdersStateMachine").path("Properties").path("Tags");

        assertTrue(tags.isArray());
        assertEquals(1, tags.size(), "an empty Tags map must not emit zero entries; SAM still adds its own");
        assertEquals("stateMachine:createdBy", tags.get(0).path("Key").asString());
        assertEquals("SAM", tags.get(0).path("Value").asString());
    }

    @Test
    void expandSamTemplate_stateMachineTagValueKeepsItsJsonType() throws Exception {
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Resources": {
                "OrdersStateMachine": {
                  "Type": "AWS::Serverless::StateMachine",
                  "Properties": {
                    "Role": "arn:aws:iam::000000000000:role/orders-sfn-role",
                    "DefinitionUri": "s3://asl-definitions/orders.asl.json",
                    "Tags": {
                      "project-id": 12345678,
                      "environment": { "Ref": "Environment" }
                    }
                  }
                }
              }
            }
            """);

        JsonNode tags = processor.expandSamTemplate(template)
                .path("Resources").path("OrdersStateMachine").path("Properties").path("Tags");

        JsonNode projectIdTag = null;
        JsonNode environmentTag = null;
        for (JsonNode tag : tags) {
            if ("project-id".equals(tag.path("Key").asString())) {
                projectIdTag = tag;
            }
            if ("environment".equals(tag.path("Key").asString())) {
                environmentTag = tag;
            }
        }

        assertTrue(projectIdTag.path("Value").isNumber(),
                "a numeric tag value must survive as a JSON number, not be stringified");
        assertEquals(12345678, projectIdTag.path("Value").asInt());
        assertTrue(environmentTag.path("Value").isObject(),
                "an intrinsic tag value must survive as an object, not be stringified");
        assertEquals("Environment", environmentTag.path("Value").path("Ref").asString());
    }

    @Test
    void expandSamTemplate_stateMachineWithInlineDefinition() throws Exception {
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Resources": {
                "OrdersStateMachine": {
                  "Type": "AWS::Serverless::StateMachine",
                  "Properties": {
                    "Role": "arn:aws:iam::000000000000:role/orders-sfn-role",
                    "Definition": {
                      "StartAt": "Done",
                      "States": { "Done": { "Type": "Pass", "End": true } }
                    }
                  }
                }
              }
            }
            """);

        JsonNode machine = processor.expandSamTemplate(template).path("Resources").path("OrdersStateMachine");
        JsonNode props = machine.path("Properties");

        assertEquals("AWS::StepFunctions::StateMachine", machine.path("Type").asString(),
                "a Definition-only machine must still be expanded to the native type");
        assertTrue(props.path("DefinitionS3Location").isMissingNode(),
                "no DefinitionUri was given, so no DefinitionS3Location must appear");
        assertEquals("Done", props.path("Definition").path("StartAt").asString());
        assertEquals("Pass", props.path("Definition").path("States").path("Done").path("Type").asString());
    }

    @Test
    void expandSamTemplate_stateMachineWithNeitherDefinitionNorDefinitionUriIsRejected() throws Exception {
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Resources": {
                "OrdersStateMachine": {
                  "Type": "AWS::Serverless::StateMachine",
                  "Properties": {
                    "Role": "arn:aws:iam::000000000000:role/orders-sfn-role"
                  }
                }
              }
            }
            """);

        AwsException exception = assertThrows(AwsException.class,
                () -> processor.expandSamTemplate(template));

        // Measured against real AWS, us-east-1, create-change-set: a StateMachine with neither
        // Definition nor DefinitionUri is rejected before a single resource is provisioned,
        // rather than emitting an AWS::StepFunctions::StateMachine with no definition at all.
        assertEquals("ValidationError", exception.getErrorCode());
        assertEquals("Resource with id [OrdersStateMachine] is invalid. Either 'Definition' or "
                        + "'DefinitionUri' property must be specified.",
                exception.getMessage());
    }

    @Test
    void expandSamTemplate_stateMachineWithBothDefinitionAndDefinitionUriIsRejected() throws Exception {
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Resources": {
                "OrdersStateMachine": {
                  "Type": "AWS::Serverless::StateMachine",
                  "Properties": {
                    "Role": "arn:aws:iam::000000000000:role/orders-sfn-role",
                    "Definition": {
                      "StartAt": "Done",
                      "States": { "Done": { "Type": "Pass", "End": true } }
                    },
                    "DefinitionUri": "s3://asl-definitions/orders.asl.json"
                  }
                }
              }
            }
            """);

        AwsException exception = assertThrows(AwsException.class,
                () -> processor.expandSamTemplate(template));

        // Measured against real AWS, us-east-1, create-change-set: a StateMachine declaring both
        // Definition and a resolvable DefinitionUri is rejected, not expanded into one native
        // resource carrying both Definition and DefinitionS3Location.
        assertEquals("ValidationError", exception.getErrorCode());
        assertEquals("Resource with id [OrdersStateMachine] is invalid. Specify either "
                        + "'Definition' or 'DefinitionUri' property and not both.",
                exception.getMessage());
    }

    @Test
    void unexpandedSamResourceTypeWarns() throws Exception {
        // A SAM type this processor cannot expand is left in the template, where the provisioner
        // stubs it. Reported at debug that is the first of two stacked silences on one path, so
        // the type reaches the stub arm with nothing said about the expansion that never happened.
        JsonNode template = objectMapper.readTree("""
            {
              "Transform": "AWS::Serverless-2016-10-31",
              "Resources": {
                "MyApp": {
                  "Type": "AWS::Serverless::Application",
                  "Properties": {
                    "Location": "s3://example-templates/app.yaml"
                  }
                }
              }
            }
            """);

        List<LogRecord> logged = LogCapture.capture(SamTransformProcessor.class,
                () -> processor.expandSamTemplate(template));

        String expected = "Unsupported SAM resource type AWS::Serverless::Application (MyApp): "
                + "left in the template for the CloudFormation provisioner.";
        assertTrue(logged.stream().anyMatch(r ->
                        r.getLevel().intValue() >= Level.WARNING.intValue()
                                && expected.equals(LogCapture.formatted(r))),
                "expected the unexpanded SAM type to be reported at warn, got: "
                        + logged.stream().map(r -> r.getLevel() + " " + LogCapture.formatted(r)).toList());
    }
}
