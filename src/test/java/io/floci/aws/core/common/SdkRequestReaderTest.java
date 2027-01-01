package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.node.ObjectNode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SdkRequestReaderTest {

    private static final String SDK = "software.amazon.awssdk.services.";

    private static ObjectNode read(String target, String input) {
        String[] action = target.split(":");
        return SdkRequestReader.read(SdkRequestReader.Reader.EVENTBRIDGE_V2, action[0], action[1],
                JacksonConfig.jsonMapper().readTree(input));
    }

    private static SdkRequestReader.UnreadableException failure(String target, String input) {
        return assertThrows(SdkRequestReader.UnreadableException.class, () -> read(target, input));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '\0', value = {
            "ecs:runTask|Overrides|'x'|Cannot construct instance of `#ecs.model.TaskOverride$BuilderImpl` (although at least one Creator exists): no String-argument constructor/factory method to deserialize from String value ('x')",
            "ecs:runTask|Overrides|5|Cannot construct instance of `#ecs.model.TaskOverride$BuilderImpl` (although at least one Creator exists): no int/Int-argument constructor/factory method to deserialize from Number value (5)",
            "ecs:runTask|Overrides|1.5|Cannot construct instance of `#ecs.model.TaskOverride$BuilderImpl` (although at least one Creator exists): no double/Double-argument constructor/factory method to deserialize from Number value (1.5)",
            "ecs:runTask|Overrides|true|Cannot construct instance of `#ecs.model.TaskOverride$BuilderImpl` (although at least one Creator exists): no boolean/Boolean-argument constructor/factory method to deserialize from boolean value (true)",
            "ecs:runTask|Overrides|[]|Cannot deserialize value of type `#ecs.model.TaskOverride$BuilderImpl` from Array value (token `JsonToken.START_ARRAY`)",
            "ecs:runTask|Overrides|\"\"|Cannot coerce empty String (\"\") to `#ecs.model.TaskOverride$BuilderImpl` value (but could if coercion was enabled using `CoercionConfig`)",
            "ecs:runTask|Overrides|\" \"|Cannot coerce empty String (\"\") to `#ecs.model.TaskOverride$BuilderImpl` value (but could if coercion was enabled using `CoercionConfig`)",
            "dynamodb:updateTable|SseSpecification|'x'|Cannot construct instance of `#dynamodb.model.SSESpecification$BuilderImpl` (although at least one Creator exists): no String-argument constructor/factory method to deserialize from String value ('x')",
            "iam:tagRole|Tags|'x'|Cannot deserialize value of type `java.util.ArrayList<#iam.model.Tag$BuilderImpl>` from String value (token `JsonToken.VALUE_STRING`)",
            "iam:tagRole|Tags|\"\"|Cannot deserialize value of type `java.util.ArrayList<#iam.model.Tag$BuilderImpl>` from String value (token `JsonToken.VALUE_STRING`)",
            "iam:tagRole|Tags|{}|Cannot deserialize value of type `java.util.ArrayList<#iam.model.Tag$BuilderImpl>` from Object value (token `JsonToken.START_OBJECT`)",
            "ec2:startInstances|InstanceIds|\"\"|Cannot coerce empty String (\"\") to element of `java.util.ArrayList` (but could if coercion was enabled using `CoercionConfig`)",
            "ec2:startInstances|InstanceIds|5|Cannot deserialize value of type `java.util.ArrayList<java.lang.String>` from Integer value (token `JsonToken.VALUE_NUMBER_INT`)",
            "elasticloadbalancing:deleteLoadBalancerListeners|LoadBalancerPorts|'x'|Cannot deserialize value of type `java.util.ArrayList<java.lang.Integer>` from String value (token `JsonToken.VALUE_STRING`)",
            "servicecatalog:copyProduct|SourceProvisioningArtifactIdentifiers|{}|Cannot deserialize value of type `java.util.ArrayList<java.util.Map<java.lang.String,java.lang.String>>` from Object value (token `JsonToken.START_OBJECT`)",
            "codebuild:createWebhook|FilterGroups|{}|Cannot deserialize value of type `java.util.ArrayList<java.util.Collection<#codebuild.model.WebhookFilter$BuilderImpl>>` from Object value (token `JsonToken.START_OBJECT`)",
            "bedrockagentcorecontrol:updateDatasetExamples|Examples|{}|Cannot deserialize value of type `java.util.ArrayList<software.amazon.awssdk.core.document.Document>` from Object value (token `JsonToken.START_OBJECT`)",
            "lambda:tagResource|Tags|'x'|Cannot construct instance of `java.util.LinkedHashMap` (although at least one Creator exists): no String-argument constructor/factory method to deserialize from String value ('x')",
            "lambda:tagResource|Tags|\"\"|Cannot coerce empty String (\"\") to element of `java.util.LinkedHashMap` (but could if coercion was enabled using `CoercionConfig`)",
            "lambda:tagResource|Tags|\" \"|Cannot coerce empty String (\"\") to element of `java.util.LinkedHashMap` (but could if coercion was enabled using `CoercionConfig`)",
            "lambda:tagResource|Tags|5|The value for the field 'Tags' must be an OBJECT but was VALUE_NUMBER_INT",
            "lambda:tagResource|Tags|[]|The value for the field 'Tags' must be an OBJECT but was START_ARRAY",
            "ecs:runTask|EnableExecuteCommand|1.5|Cannot deserialize value of type `java.lang.Boolean` from Floating-point value (token `JsonToken.VALUE_NUMBER_FLOAT`)",
            "ecs:runTask|EnableExecuteCommand|{}|Cannot deserialize value of type `java.lang.Boolean` from Object value (token `JsonToken.START_OBJECT`)",
            "ecs:runTask|EnableExecuteCommand|\"yes\"|Cannot deserialize value of type `java.lang.Boolean` from String \"yes\": only \"true\" or \"false\" recognized",
            "ecs:runTask|EnableExecuteCommand|\"tRUE\"|Cannot deserialize value of type `java.lang.Boolean` from String \"tRUE\": only \"true\" or \"false\" recognized",
            "ecs:runTask|Count|\"5\"|The value for the field 'Count' must be an INTEGER",
            "ecs:runTask|Count|1.0|The value for the field 'Count' must be an INTEGER",
            "ecs:runTask|Count|99999999999|Numeric value (99999999999) out of range of int (-2147483648 - 2147483647)",
            "ecs:runTask|LaunchType|5|The value for the field 'LaunchType' must be a STRING",
            "appconfig:updateDeploymentStrategy|GrowthFactor|true|Cannot deserialize value of type `java.lang.Float` from Boolean value (token `JsonToken.VALUE_TRUE`)",
            "appconfig:updateDeploymentStrategy|GrowthFactor|\" x \"|Cannot deserialize value of type `java.lang.Float` from String \"x\": not a valid `Float` value",
            "autoscaling:executePolicy|MetricValue|\"1.5\"|The value for the field 'MetricValue' must be a NUMBER",
            "autoscaling:putScheduledUpdateGroupAction|StartTime|5|The value for the field 'StartTime' must be a TIMESTAMP STRING",
            "autoscaling:putScheduledUpdateGroupAction|StartTime|\"2026-01-01\"|The value for the field 'StartTime' could not be parsed as a TIMESTAMP STRING",
            "autoscaling:putScheduledUpdateGroupAction|StartTime|\"2026-01-01T00:00:00\"|The value for the field 'StartTime' could not be parsed as a TIMESTAMP STRING",
            "autoscaling:putScheduledUpdateGroupAction|StartTime|\"\"|The value for the field 'StartTime' could not be parsed as a TIMESTAMP STRING",
            "kinesis:putRecord|Data|{}|The value for the field 'Data' must be a STRING"})
    void aValueOfTheWrongType_failsAtItsMember(String target, String member, String value, String message) {
        SdkRequestReader.UnreadableException e = failure(target,
                "{\"" + member + "\":" + ("'x'".equals(value) ? "\"x\"" : value) + "}");

        assertEquals(message.replace("#", SDK), e.getMessage());
        assertTrue(e.referenceChain().matches("software\\.amazon\\.awssdk\\.services\\.[a-z0-9]+\\.model\\.[A-Za-z]+"
                + "Request\\$BuilderImpl\\[\"" + member + "\"]"), e.referenceChain());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '\0', value = {
            "dynamodb:updateTable|{\"ProvisionedThroughput\":{\"ReadCapacityUnits\":1.5}}|The value for the field 'ReadCapacityUnits' must be a LONG INTEGER|#dynamodb.model.UpdateTableRequest$BuilderImpl[\"ProvisionedThroughput\"]->#dynamodb.model.ProvisionedThroughput$BuilderImpl[\"ReadCapacityUnits\"]",
            "dynamodb:updateTable|{\"ProvisionedThroughput\":{\"ReadCapacityUnits\":99999999999999999999}}|Numeric value (99999999999999999999) out of range of long (-9223372036854775808 - 9223372036854775807)|#dynamodb.model.UpdateTableRequest$BuilderImpl[\"ProvisionedThroughput\"]->#dynamodb.model.ProvisionedThroughput$BuilderImpl[\"ReadCapacityUnits\"]",
            "lambda:tagResource|{\"Tags\":{\"a\":5}}|The value for the field 'a' must be a STRING|#lambda.model.TagResourceRequest$BuilderImpl[\"Tags\"]->java.util.LinkedHashMap[\"a\"]",
            "iam:tagRole|{\"Tags\":[null,5]}|Cannot construct instance of `#iam.model.Tag$BuilderImpl` (although at least one Creator exists): no int/Int-argument constructor/factory method to deserialize from Number value (5)|#iam.model.TagRoleRequest$BuilderImpl[\"Tags\"]->java.util.ArrayList[1]",
            "ec2:startInstances|{\"InstanceIds\":[true]}|The value for the field 'null' must be a STRING|#ec2.model.StartInstancesRequest$BuilderImpl[\"InstanceIds\"]->java.util.ArrayList[0]",
            "codebuild:createWebhook|{\"FilterGroups\":[\"x\"]}|Cannot deserialize value of type `java.util.ArrayList<#codebuild.model.WebhookFilter$BuilderImpl>` from String value (token `JsonToken.VALUE_STRING`)|#codebuild.model.CreateWebhookRequest$BuilderImpl[\"FilterGroups\"]->java.util.ArrayList[0]"})
    void aNestedValueOfTheWrongType_failsWithTheWayToIt(String target, String input, String message, String chain) {
        SdkRequestReader.UnreadableException e = failure(target, input);

        assertEquals(message.replace("#", SDK), e.getMessage());
        assertEquals(chain.replace("#", SDK), e.referenceChain());
    }

    @Test
    void anUnknownMember_isReportedWithTheKnownOnes() {
        String oneMember = failure("cloudwatch:deleteAlarms", "{\"X\":1}").getMessage();
        assertEquals("Unrecognized field \"X\" (class " + SDK + "cloudwatch.model.DeleteAlarmsRequest$BuilderImpl), "
                + "not marked as ignorable (one known property: \"AlarmNames\")", oneMember);

        String value = failure("dynamodb:putItem", "{\"Item\":{\"a\":{\"X\":1}}}").getMessage();
        assertTrue(value.contains("(11 known properties: "), value);
        assertTrue(value.contains("\"Nul\", \"Null\""), value);

        String many = failure("rds:modifyDBInstance", "{\"Bogus\":1}").getMessage();
        assertTrue(many.startsWith("Unrecognized field \"Bogus\" (class " + SDK
                + "rds.model.ModifyDbInstanceRequest$BuilderImpl), not marked as ignorable ("), many);
        assertTrue(many.endsWith("\" [truncated])"), many);
    }

    @ParameterizedTest
    @CsvSource({"1,true", "0,false", "\"true\",true", "\" True \",true", "\"FALSE\",false"})
    void aBooleanIsReadFromANumberAndFromText(String value, String read) {
        assertEquals("{\"EnableExecuteCommand\":" + read + "}",
                read("ecs:runTask", "{\"EnableExecuteCommand\":" + value + "}").toString());
    }

    @Test
    void aFloatIsReadFromText() {
        assertEquals("{\"GrowthFactor\":1.5}",
                read("appconfig:updateDeploymentStrategy", "{\"GrowthFactor\":\"1.5\"}").toString());
    }

    @Test
    void aNullMember_isLeftOutAndANullItemStays() {
        assertEquals("{\"Tags\":[null,{\"Key\":\"k\"}]}", read("iam:tagRole",
                "{\"RoleName\":null,\"Tags\":[null,{\"Key\":\"k\",\"Value\":null}]}").toString());
        assertEquals("{\"Tags\":{}}", read("lambda:tagResource", "{\"Tags\":{\"a\":null}}").toString());
        assertEquals("{}", read("ecs:runTask", "{\"EnableExecuteCommand\":\"\"}").toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"a\":1}", "[1,\"x\"]", "5", "true", "\"h\u00e9\"", "\"\""})
    void aStreamedMember_isTheJsonTextOfItsValue(String value) {
        assertEquals(value, read("s3:putObject", "{\"Body\":" + value + "}").path("Body").stringValue());
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"a\":1}", "[1,\"x\"]", "5", "\"x\""})
    void aDocument_isAnyValue(String value) {
        String input = "{\"Settings\":" + value + "}";

        assertEquals(input, read("cognitoidentityprovider:updateManagedLoginBranding", input).toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"[]", "\"x\"", "5", "null"})
    void anInputThatIsNotAnObject_isAnEmptyRequest(String input) {
        assertTrue(read("sqs:sendMessage", input).isEmpty());
    }

    private static ObjectNode readByStepFunctions(String target, String input) {
        String[] action = target.split(":");
        return SdkRequestReader.read(SdkRequestReader.Reader.STEP_FUNCTIONS, action[0], action[1],
                JacksonConfig.jsonMapper().readTree(input.replace('\'', '"')));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '\0', value = {
            "sqs:listQueues|{'NextToke':'x'}|The field \"NextToke\" is not supported by Step Functions. Did you mean 'NextToken'?",
            "sqs:listQueues|{'Next':'x'}|The field \"Next\" is not supported by Step Functions. Did you mean 'NextToken'?",
            "sqs:listQueues|{'Nex':'x'}|The field \"Nex\" is not supported by Step Functions",
            "sqs:listQueues|{'nexttoken':'x'}|The field \"nexttoken\" is not supported by Step Functions. Did you mean 'NextToken'?",
            "sqs:listQueues|{'NEXTTOKEN':'x'}|The field \"NEXTTOKEN\" is not supported by Step Functions",
            "sqs:listQueues|{'NextTokenXXXXX':'x'}|The field \"NextTokenXXXXX\" is not supported by Step Functions. Did you mean 'NextToken'?",
            "sqs:listQueues|{'NextTokenXXXXXX':'x'}|The field \"NextTokenXXXXXX\" is not supported by Step Functions",
            "ec2:describeRegions|{'Filters':[{'XX':'x'}]}|The field \"XX\" is not supported by Step Functions. Did you mean 'Name'?",
            "dynamodb:putItem|{'Item':{'a':{'bool':true}}}|The field \"bool\" is not supported by Step Functions. Did you mean 'Bool'?",
            "sqs:sendMessage|{'Bogus':null}|The field \"Bogus\" is not supported by Step Functions",
            "secretsmanager:createSecret|{'SecretString':true}|The value for the field 'SecretString' must be a STRING",
            "kms:encrypt|{'Plaintext':5}|The value for the field 'Plaintext' must be a STRING",
            "ssm:getParameters|{'Names':[1]}|The value for the field 'null' must be a STRING",
            "cloudwatchlogs:tagResource|{'Tags':[1]}|The value for the field 'Tags' must be an OBJECT but was START_ARRAY",
    })
    void aValueStepFunctionsDoesNotRead_failsInItsWords(String target, String input, String message) {
        assertEquals(message, assertThrows(SdkRequestReader.UnreadableException.class,
                () -> readByStepFunctions(target, input)).getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '\0', value = {
            "secretsmanager:createSecret|{'SecretString':{'a':1}}|{'SecretString':'{\\'a\\':1}'}",
            "secretsmanager:createSecret|{'SecretString':[1]}|{'SecretString':'[1]'}",
            "kms:encrypt|{'Plaintext':{'a':1}}|{'Plaintext':'{\\'a\\':1}'}",
            "ssm:getParameters|{'Names':[{'a':1}]}|{'Names':['{\\'a\\':1}']}",
            "cloudwatchlogs:tagResource|{'Tags':{'k':{'a':1}}}|{'Tags':{'k':'{\\'a\\':1}'}}",
    })
    void anObjectOrAnArrayForATextMember_isItsJsonTextInStepFunctions(String target, String input, String expected) {
        assertEquals(expected.replace('\'', '"'), readByStepFunctions(target, input).toString());
    }
}
