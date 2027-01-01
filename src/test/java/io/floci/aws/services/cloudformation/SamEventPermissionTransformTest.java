package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A SAM function's {@code DeadLetterQueue}, its {@code SNS}, {@code S3}, {@code EventBridgeRule},
 * {@code CloudWatchEvent}, {@code Schedule} and {@code ScheduleV2} events, and the AWS managed policies of the role SAM
 * creates for it, expanded as AWS's SAM translator expands them: each expectation is what the translator's own tests
 * record it writing for the same template ({@code tests/translator/output} of aws/serverless-application-model:
 * {@code function_with_dlq}, {@code sns}, {@code sns_sqs}, {@code sns_existing_sqs}, {@code eventbridgerule_with_dlq},
 * {@code function_with_tracing} and its {@code aws-cn} output, {@code sqs}, and the
 * {@code error_function_with_*_dlq_*} errors). The {@code Schedule} event combines
 * {@code eventbridgerule_schedule_properties}, {@code eventbridgerule_with_retry_policy} and
 * {@code eventbridgerule_with_dlq}; its {@code Input} and its missing {@code Schedule}, which no output there records,
 * follow the translator's {@code Schedule} class. {@code ScheduleV2} is {@code function_with_event_schedule_state},
 * {@code eventbridgerule_with_dlq} and {@code error_function_with_schedulev2}; what these do not record, a queue SAM
 * makes, a given role and an alias, follows the translator's {@code SchedulerEventSource} class. The {@code S3} event
 * combines {@code s3_with_dependsOn}, {@code s3_filter} and {@code s3_existing_lambda_notification_configuration}, and
 * is {@code s3_with_condition}, {@code error_s3_*} and {@code error_function_invalid_s3_event}; several events in one
 * list and a missing property follow the translator's {@code S3} class.
 *
 * <p>{@code AlexaSkill}, {@code IoTRule} and {@code Cognito} events are {@code alexa_skill},
 * {@code alexa_skill_with_skill_id}, {@code iot_rule}, {@code cognito_userpool_with_event} and the
 * {@code error_cognito_*} errors; what these do not record follows the translator's classes of those names.
 */
class SamEventPermissionTransformTest {

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final SamTransformProcessor processor = new SamTransformProcessor(mapper);

    private JsonNode expand(String functionProperties, String otherResources) {
        return processor.expandSamTemplate(mapper.readTree("""
                {"Transform":"AWS::Serverless-2016-10-31","Resources":{
                  "Fn":{"Type":"AWS::Serverless::Function","Properties":{
                    "CodeUri":"s3://sam-demo-bucket/hello.zip","Handler":"index.handler","Runtime":"python3.13"%s}}%s
                }}
                """.formatted(functionProperties, otherResources))).path("Resources");
    }

    private static final String POLICY = "arn:${AWS::Partition}:iam::aws:policy/";

    private List<String> managedPolicies(JsonNode resources, String role) {
        return resources.at("/" + role + "/Properties/ManagedPolicyArns").valueStream()
                .map(policy -> policy.isString() ? policy.asString() : policy.path("Fn::Sub").asString()).toList();
    }

    private AwsException refused(String functionProperties) {
        return assertThrows(AwsException.class, () -> expand(functionProperties, ""));
    }

    @ParameterizedTest
    @CsvSource({"SNS, sns:Publish", "SQS, sqs:SendMessage"})
    void aDeadLetterQueueIsTheFunctionsAndItsRoleMaySendToIt(String type, String action) {
        JsonNode resources = expand(",\"DeadLetterQueue\":{\"Type\":\"" + type + "\",\"TargetArn\":\"arn\"}", "");

        assertEquals(mapper.readTree("{\"TargetArn\":\"arn\"}"), resources.at("/Fn/Properties/DeadLetterConfig"));
        assertEquals(mapper.readTree("""
                [{"PolicyName":"DeadLetterQueuePolicy","PolicyDocument":{"Version":"2012-10-17","Statement":[
                  {"Action":"%s","Resource":"arn","Effect":"Allow"}]}}]
                """.formatted(action)), resources.at("/FnRole/Properties/Policies"));
    }

    @Test
    void aDeadLetterQueueOfAFunctionWithARoleOfItsOwnGetsNoPolicy() {
        JsonNode resources = expand(",\"Role\":\"arn:aws:iam::000000000000:role/own\","
                + "\"DeadLetterQueue\":{\"Type\":\"SQS\",\"TargetArn\":\"arn\"}", "");

        assertEquals("arn", resources.at("/Fn/Properties/DeadLetterConfig/TargetArn").asString());
        assertFalse(resources.has("FnRole"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "{\"Type\":[\"SQS\"],\"TargetArn\":\"arn\"} | Property 'DeadLetterQueue.Type' should be a string.",
        "{\"Type\":\"SQS\"} | 'DeadLetterQueue' requires Type and TargetArn properties to be specified.",
        "{\"Type\":\"Queue\",\"TargetArn\":\"arn\"} | 'DeadLetterQueue' requires Type of ['SQS', 'SNS']",
        "\"arn\" | Type of property 'DeadLetterQueue' is invalid.",
    })
    void aDeadLetterQueueIsRefusedAsSamRefusesIt(String deadLetterQueue, String message) {
        assertEquals("Resource with id [Fn] is invalid. " + message,
                refused(",\"DeadLetterQueue\":" + deadLetterQueue).getMessage());
    }

    @Test
    void anSnsEventSubscribesTheFunctionAndLetsSnsInvokeIt() {
        JsonNode resources = expand(",\"Events\":{\"Note\":{\"Type\":\"SNS\",\"Properties\":{"
                + "\"Topic\":{\"Ref\":\"Notifications\"}}}}", ",\"Notifications\":{\"Type\":\"AWS::SNS::Topic\"}");

        assertEquals(mapper.readTree("""
                {"Type":"AWS::SNS::Subscription","Properties":{"Protocol":"lambda",
                  "Endpoint":{"Fn::GetAtt":["Fn","Arn"]},"TopicArn":{"Ref":"Notifications"}}}
                """), resources.path("FnNote"));
        assertEquals(mapper.readTree("""
                {"Type":"AWS::Lambda::Permission","Properties":{"Action":"lambda:InvokeFunction",
                  "Principal":"sns.amazonaws.com","SourceArn":{"Ref":"Notifications"},"FunctionName":{"Ref":"Fn"}}}
                """), resources.path("FnNotePermission"));
    }

    @Test
    void anSnsEventWithItsOwnQueueSubscribesAQueueTheTopicMaySendTo() {
        JsonNode resources = expand(",\"Events\":{\"Note\":{\"Type\":\"SNS\",\"Properties\":{"
                + "\"Topic\":{\"Ref\":\"Notifications\"},\"SqsSubscription\":true,"
                + "\"FilterPolicy\":{\"store\":[\"example_corp\"]},\"FilterPolicyScope\":\"MessageAttributes\"}}}",
                ",\"Notifications\":{\"Type\":\"AWS::SNS::Topic\"}");

        JsonNode queueArn = mapper.readTree("{\"Fn::GetAtt\":[\"FnNoteQueue\",\"Arn\"]}");
        assertEquals("AWS::SQS::Queue", resources.at("/FnNoteQueue/Type").asString());
        assertFalse(resources.at("/FnNoteQueue/Properties").has("FifoQueue"));
        assertEquals(mapper.readTree("""
                {"PolicyDocument":{"Version":"2012-10-17","Statement":[{"Action":"sqs:SendMessage","Effect":"Allow",
                  "Principal":"*","Resource":{"Fn::GetAtt":["FnNoteQueue","Arn"]},
                  "Condition":{"ArnEquals":{"aws:SourceArn":{"Ref":"Notifications"}}}}]},
                 "Queues":[{"Ref":"FnNoteQueue"}]}
                """), resources.at("/FnNoteQueuePolicy/Properties"));
        assertEquals(mapper.readTree("""
                {"Protocol":"sqs","Endpoint":{"Fn::GetAtt":["FnNoteQueue","Arn"]},"TopicArn":{"Ref":"Notifications"},
                 "FilterPolicy":{"store":["example_corp"]},"FilterPolicyScope":"MessageAttributes"}
                """), resources.at("/FnNote/Properties"));
        assertEquals(mapper.readTree("""
                {"FunctionName":{"Ref":"Fn"},"EventSourceArn":{"Fn::GetAtt":["FnNoteQueue","Arn"]},
                 "BatchSize":10,"Enabled":true}
                """), resources.at("/FnNoteEventSourceMapping/Properties"));
        assertEquals(queueArn, resources.at("/FnNoteEventSourceMapping/Properties/EventSourceArn"));
        assertFalse(resources.has("FnNotePermission"));
    }

    @Test
    void anSnsEventOfAFifoTopicMakesAFifoQueue() {
        JsonNode resources = expand(",\"Events\":{\"Note\":{\"Type\":\"SNS\",\"Properties\":{"
                + "\"Topic\":{\"Fn::GetAtt\":[\"Notifications\",\"TopicArn\"]},\"SqsSubscription\":true}}}",
                ",\"Notifications\":{\"Type\":\"AWS::SNS::Topic\",\"Properties\":{\"FifoTopic\":true}}");

        assertTrue(resources.at("/FnNoteQueue/Properties/FifoQueue").asBoolean());
    }

    @Test
    void anSnsEventWithAQueueOfTheTemplateGivesThatQueueThePolicy() {
        JsonNode resources = expand(",\"Events\":{\"Note\":{\"Type\":\"SNS\",\"Properties\":{"
                + "\"Topic\":{\"Ref\":\"Notifications\"},\"SqsSubscription\":{\"QueueUrl\":{\"Ref\":\"Queue\"},"
                + "\"QueueArn\":{\"Fn::GetAtt\":[\"Queue\",\"Arn\"]},\"QueuePolicyLogicalId\":\"NotificationA\","
                + "\"BatchSize\":8,\"Enabled\":false}}}}",
                ",\"Notifications\":{\"Type\":\"AWS::SNS::Topic\"},\"Queue\":{\"Type\":\"AWS::SQS::Queue\"}");

        assertEquals(mapper.readTree("""
                {"PolicyDocument":{"Version":"2012-10-17","Statement":[{"Action":"sqs:SendMessage","Effect":"Allow",
                  "Principal":"*","Resource":{"Fn::GetAtt":["Queue","Arn"]},
                  "Condition":{"ArnEquals":{"aws:SourceArn":{"Ref":"Notifications"}}}}]},
                 "Queues":[{"Ref":"Queue"}]}
                """), resources.at("/NotificationA/Properties"));
        assertEquals(8, resources.at("/FnNoteEventSourceMapping/Properties/BatchSize").asInt());
        assertTrue(resources.at("/FnNoteEventSourceMapping/Properties/Enabled").asBoolean());
        assertFalse(resources.has("FnNoteQueue"));
    }

    @Test
    void anSnsEventWithAQueueOfNoArnIsRefused() {
        assertEquals("Resource with id [Fn] is invalid. Event with id [Note] is invalid. No QueueARN or QueueURL "
                + "provided.", refused(",\"Events\":{\"Note\":{\"Type\":\"SNS\",\"Properties\":{"
                + "\"Topic\":\"arn:aws:sns:us-east-1:000000000000:t\",\"SqsSubscription\":{\"QueueUrl\":\"u\"}}}}")
                .getMessage());
    }

    @Test
    void anS3EventNotifiesTheFunctionOnceS3MayInvokeIt() {
        JsonNode resources = expand(",\"Events\":{\"Upload\":{\"Type\":\"S3\",\"Properties\":{"
                + "\"Bucket\":{\"Ref\":\"Images\"},\"Events\":[\"s3:ObjectCreated:*\",\"s3:ObjectRemoved:*\"],"
                + "\"Filter\":{\"S3Key\":{\"Rules\":[{\"Name\":\"suffix\",\"Value\":\".jpg\"}]}}}}}",
                ",\"Topic\":{\"Type\":\"AWS::SNS::Topic\"},\"Images\":{\"Type\":\"AWS::S3::Bucket\",\"DependsOn\":\"Topic\"}");

        assertEquals(mapper.readTree("""
                {"Type":"AWS::S3::Bucket","DependsOn":["Topic","FnUploadPermission"],
                 "Properties":{"NotificationConfiguration":{"LambdaConfigurations":[
                  {"Function":{"Fn::GetAtt":["Fn","Arn"]},"Event":"s3:ObjectCreated:*",
                   "Filter":{"S3Key":{"Rules":[{"Name":"suffix","Value":".jpg"}]}}},
                  {"Function":{"Fn::GetAtt":["Fn","Arn"]},"Event":"s3:ObjectRemoved:*",
                   "Filter":{"S3Key":{"Rules":[{"Name":"suffix","Value":".jpg"}]}}}]}}}
                """), resources.path("Images"));
        assertEquals(mapper.readTree("""
                {"Type":"AWS::Lambda::Permission","Properties":{"Action":"lambda:InvokeFunction",
                  "Principal":"s3.amazonaws.com","SourceAccount":{"Ref":"AWS::AccountId"},"FunctionName":{"Ref":"Fn"}}}
                """), resources.path("FnUploadPermission"));
    }

    @Test
    void anS3EventKeepsTheBucketsNotificationsAndRepeatsNone() {
        String deletes = "{\"Function\":\"arn:other\",\"Event\":\"s3:ObjectRemoved:*\"}";
        String creates = "{\"Function\":{\"Fn::GetAtt\":[\"Fn\",\"Arn\"]},\"Event\":\"s3:ObjectCreated:*\"}";
        JsonNode resources = expand(",\"Events\":{\"Upload\":{\"Type\":\"S3\",\"Properties\":{"
                + "\"Bucket\":{\"Ref\":\"Images\"},\"Events\":\"s3:ObjectCreated:*\"}}}",
                ",\"Images\":{\"Type\":\"AWS::S3::Bucket\",\"Properties\":{\"NotificationConfiguration\":{"
                + "\"LambdaConfigurations\":[" + deletes + "," + creates + "]}}}");

        assertEquals(mapper.readTree("[" + deletes + "," + creates + "]"),
                resources.at("/Images/Properties/NotificationConfiguration/LambdaConfigurations"));
    }

    @Test
    void anS3EventOfAConditionalFunctionIsConditional() {
        JsonNode resources = processor.expandSamTemplate(mapper.readTree("""
                {"Transform":"AWS::Serverless-2016-10-31","Conditions":{"On":{"Fn::Equals":["a","a"]}},"Resources":{
                  "Images":{"Type":"AWS::S3::Bucket"},
                  "Fn":{"Type":"AWS::Serverless::Function","Condition":"On","Properties":{"CodeUri":"s3://b/k.zip",
                    "Handler":"index.handler","Runtime":"python3.13","Events":{"Upload":{"Type":"S3","Properties":{
                      "Bucket":{"Ref":"Images"},"Events":"s3:ObjectCreated:*"}}}}}}}
                """)).path("Resources");

        assertEquals(mapper.readTree("""
                {"Type":"AWS::S3::Bucket","Properties":{
                  "Tags":[{"Key":"sam:ConditionalDependsOn:FnUploadPermission",
                    "Value":{"Fn::If":["On",{"Ref":"FnUploadPermission"},"no dependency"]}}],
                  "NotificationConfiguration":{"LambdaConfigurations":[{"Fn::If":["On",
                    {"Function":{"Fn::GetAtt":["Fn","Arn"]},"Event":"s3:ObjectCreated:*"},
                    {"Ref":"AWS::NoValue"}]}]}}}
                """), resources.path("Images"));
        assertEquals("On", resources.at("/FnUploadPermission/Condition").asString());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "{\"Events\":\"e\"} | {} | [FnUpload] is invalid. Missing required property 'Bucket'.",
        "{\"Bucket\":{\"Ref\":\"Images\"}} | {} | [FnUpload] is invalid. Missing required property 'Events'.",
        "{\"Bucket\":{\"Ref\":\"Images\"},\"Events\":{\"Ref\":\"E\"}} | {} "
            + "| [FnUpload] is invalid. Type of property 'Events' is invalid.",
        "{\"Bucket\":\"images\",\"Events\":\"e\"} | {} | [Fn] is invalid. Event with id [Upload] is invalid. "
            + "S3 events must reference an S3 bucket in the same template.",
        "{\"Bucket\":{\"Ref\":\"Images\"},\"Events\":\"e\"} | \"text\" "
            + "| [Images] is invalid. Properties should be a map.",
        "{\"Bucket\":{\"Ref\":\"Images\"},\"Events\":\"e\"} | {\"NotificationConfiguration\":[]} "
            + "| [Images] is invalid. Property 'NotificationConfiguration' should be a map.",
        "{\"Bucket\":{\"Ref\":\"Images\"},\"Events\":\"e\"} "
            + "| {\"NotificationConfiguration\":{\"LambdaConfigurations\":{}}} "
            + "| [Images] is invalid. Invalid type for LambdaConfigurations. Must be a list.",
    })
    void anS3EventIsRefusedAsSamRefusesIt(String event, String bucket, String message) {
        assertEquals("Resource with id " + message, assertThrows(AwsException.class, () -> expand(
                ",\"Events\":{\"Upload\":{\"Type\":\"S3\",\"Properties\":" + event + "}}",
                ",\"Images\":{\"Type\":\"AWS::S3::Bucket\",\"Properties\":" + bucket + "}")).getMessage());
    }

    @Test
    void anEventOfAFunctionWithAnAliasReachesTheAlias() {
        JsonNode resources = expand(",\"AutoPublishAlias\":\"live\",\"Events\":{\"Note\":{\"Type\":\"SNS\","
                + "\"Properties\":{\"Topic\":\"arn:aws:sns:us-east-1:000000000000:t\"}}}", "");

        assertEquals(mapper.readTree("{\"Ref\":\"FnAliasLive\"}"), resources.at("/FnNote/Properties/Endpoint"));
        assertEquals(mapper.readTree("{\"Ref\":\"FnAliasLive\"}"),
                resources.at("/FnNotePermission/Properties/FunctionName"));
        assertEquals("arn:aws:sns:us-east-1:000000000000:t",
                resources.at("/FnNotePermission/Properties/SourceArn").asString());
    }

    @ParameterizedTest
    @CsvSource({"SQS, Queue", "Kinesis, Stream", "DynamoDB, Stream"})
    void aPullEventOfAFunctionWithAnAliasInvokesTheAlias(String type, String source) {
        JsonNode resources = expand(",\"AutoPublishAlias\":\"live\",\"Events\":{\"Pull\":{\"Type\":\"" + type
                + "\",\"Properties\":{\"" + source + "\":\"arn:aws:sqs:us-east-1:000000000000:q\"}}}", "");

        assertEquals(mapper.readTree("{\"Ref\":\"FnAliasLive\"}"),
                resources.at("/FnPull/Properties/FunctionName"));
    }

    @ParameterizedTest
    @CsvSource({"EventBridgeRule", "CloudWatchEvent"})
    void aRuleEventTargetsTheFunctionAndLetsEventBridgeInvokeIt(String type) {
        JsonNode resources = expand(",\"Events\":{\"OnTerminate\":{\"Type\":\"" + type + "\",\"Properties\":{"
                + "\"EventBusName\":\"ExternalEventBridge\",\"RuleName\":\"MyRule\",\"State\":\"ENABLED\","
                + "\"Pattern\":{\"detail\":{\"state\":[\"terminated\"]}},\"DeadLetterConfig\":{\"Arn\":\"ARN\"}}}}",
                "");

        assertEquals(mapper.readTree("""
                {"Type":"AWS::Events::Rule","Properties":{"EventBusName":"ExternalEventBridge",
                  "EventPattern":{"detail":{"state":["terminated"]}},"Name":"MyRule","State":"ENABLED",
                  "Targets":[{"Arn":{"Fn::GetAtt":["Fn","Arn"]},"Id":"FnOnTerminateLambdaTarget",
                    "DeadLetterConfig":{"Arn":"ARN"}}]}}
                """), resources.path("FnOnTerminate"));
        assertEquals(mapper.readTree("""
                {"Type":"AWS::Lambda::Permission","Properties":{"Action":"lambda:InvokeFunction",
                  "Principal":"events.amazonaws.com","SourceArn":{"Fn::GetAtt":["FnOnTerminate","Arn"]},
                  "FunctionName":{"Ref":"Fn"}}}
                """), resources.path("FnOnTerminatePermission"));
    }

    @Test
    void aScheduleEventMakesAScheduledRuleThatMayInvokeTheFunction() {
        JsonNode resources = expand(",\"Events\":{\"Nightly\":{\"Type\":\"Schedule\",\"Properties\":{"
                + "\"Schedule\":\"rate(1 minute)\",\"Name\":\"MyRule\",\"Description\":\"Cleanup\",\"Enabled\":false,"
                + "\"Input\":\"{}\",\"RetryPolicy\":{\"MaximumRetryAttempts\":5},\"DeadLetterConfig\":{\"Arn\":\"ARN\"}}}}",
                "");

        assertEquals(mapper.readTree("""
                {"Type":"AWS::Events::Rule","Properties":{"ScheduleExpression":"rate(1 minute)","Name":"MyRule",
                  "Description":"Cleanup","State":"DISABLED",
                  "Targets":[{"Arn":{"Fn::GetAtt":["Fn","Arn"]},"Id":"FnNightlyLambdaTarget","Input":"{}",
                    "DeadLetterConfig":{"Arn":"ARN"},"RetryPolicy":{"MaximumRetryAttempts":5}}]}}
                """), resources.path("FnNightly"));
        assertEquals(mapper.readTree("""
                {"Type":"AWS::Lambda::Permission","Properties":{"Action":"lambda:InvokeFunction",
                  "Principal":"events.amazonaws.com","SourceArn":{"Fn::GetAtt":["FnNightly","Arn"]},
                  "FunctionName":{"Ref":"Fn"}}}
                """), resources.path("FnNightlyPermission"));
    }

    @Test
    void aScheduleEventWithoutAScheduleIsRefused() {
        assertEquals("Resource with id [FnNightly] is invalid. Missing required property 'Schedule'.",
                refused(",\"Events\":{\"Nightly\":{\"Type\":\"Schedule\",\"Properties\":{\"Name\":\"MyRule\"}}}")
                        .getMessage());
    }

    private JsonNode expandScheduleV2(String eventProperties) {
        return expand(",\"Events\":{\"Nightly\":{\"Type\":\"ScheduleV2\",\"Properties\":" + eventProperties + "}}",
                "");
    }

    @Test
    void aScheduleV2EventMakesAScheduleWithARoleThatMayInvokeTheFunction() {
        JsonNode resources = expandScheduleV2("{\"ScheduleExpression\":\"rate(1 minute)\"}");

        assertEquals(mapper.readTree("""
                {"Type":"AWS::Scheduler::Schedule","Properties":{"Name":"FnNightly",
                  "ScheduleExpression":"rate(1 minute)","FlexibleTimeWindow":{"Mode":"OFF"},
                  "Target":{"Arn":{"Fn::GetAtt":["Fn","Arn"]},"RoleArn":{"Fn::GetAtt":["FnNightlyRole","Arn"]}}}}
                """), resources.path("FnNightly"));
        assertEquals(mapper.readTree("""
                {"Type":"AWS::IAM::Role","Properties":{
                  "AssumeRolePolicyDocument":{"Version":"2012-10-17","Statement":[{"Action":["sts:AssumeRole"],
                    "Effect":"Allow","Principal":{"Service":["scheduler.amazonaws.com"]}}]},
                  "Policies":[{"PolicyName":"FnNightlyLambdaPolicy","PolicyDocument":{"Statement":[{
                    "Action":"lambda:InvokeFunction","Effect":"Allow","Resource":{"Fn::GetAtt":["Fn","Arn"]}}]}}]}}
                """), resources.path("FnNightlyRole"));
        assertFalse(resources.has("FnNightlyPermission"));
    }

    @Test
    void aScheduleV2EventPassesItsPropertiesToTheScheduleAndItsBoundaryToTheRole() {
        JsonNode resources = expandScheduleV2("""
                {"ScheduleExpression":"rate(1 minute)","Name":"test-scheduler","Description":"Test Schedule",
                 "FlexibleTimeWindow":{"Mode":"FLEXIBLE","MaximumWindowInMinutes":5},"State":{"Ref":"ScheduleState"},
                 "StartDate":"2014-10-02T15:01:23","EndDate":"2015-10-02T15:01:23",
                 "ScheduleExpressionTimezone":"UTC","GroupName":"group-name","KmsKeyArn":{"Ref":"Key"},
                 "PermissionsBoundary":"boundary","Input":"{}"}""");

        assertEquals(mapper.readTree("""
                {"ScheduleExpression":"rate(1 minute)","Name":"test-scheduler","Description":"Test Schedule",
                 "FlexibleTimeWindow":{"Mode":"FLEXIBLE","MaximumWindowInMinutes":5},"State":{"Ref":"ScheduleState"},
                 "StartDate":"2014-10-02T15:01:23","EndDate":"2015-10-02T15:01:23",
                 "ScheduleExpressionTimezone":"UTC","GroupName":"group-name","KmsKeyArn":{"Ref":"Key"},
                 "Target":{"Arn":{"Fn::GetAtt":["Fn","Arn"]},"RoleArn":{"Fn::GetAtt":["FnNightlyRole","Arn"]},
                   "Input":"{}"}}
                """), resources.at("/FnNightly/Properties"));
        assertEquals("boundary", resources.at("/FnNightlyRole/Properties/PermissionsBoundary").asString());
    }

    @Test
    void aScheduleV2EventThatOmitsItsNameLeavesItToCloudFormation() {
        JsonNode resources = expandScheduleV2("{\"ScheduleExpression\":\"rate(1 minute)\",\"OmitName\":true}");

        assertFalse(resources.at("/FnNightly/Properties").has("Name"));
        assertFalse(resources.at("/FnNightly/Properties").has("OmitName"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "{\"Arn\":\"ARN\"} | \"ARN\"",
        "{\"Type\":\"SQS\"} | {\"Fn::GetAtt\":[\"FnNightlyQueue\",\"Arn\"]}",
        "{\"Type\":\"SQS\",\"QueueLogicalId\":\"Failed\"} | {\"Fn::GetAtt\":[\"Failed\",\"Arn\"]}",
    })
    void aScheduleV2EventsRoleMaySendToItsDeadLetterQueue(String deadLetterConfig, String queueArn) {
        JsonNode resources = expandScheduleV2("{\"ScheduleExpression\":\"rate(1 minute)\",\"RetryPolicy\":{"
                + "\"MaximumRetryAttempts\":5},\"DeadLetterConfig\":" + deadLetterConfig + "}");

        JsonNode target = resources.at("/FnNightly/Properties/Target");
        assertEquals(mapper.readTree("{\"Arn\":" + queueArn + "}"), target.path("DeadLetterConfig"));
        assertEquals(mapper.readTree("{\"MaximumRetryAttempts\":5}"), target.path("RetryPolicy"));
        assertEquals(mapper.readTree("""
                {"PolicyName":"FnNightlySQSPolicy","PolicyDocument":{"Statement":[{"Action":"sqs:SendMessage",
                  "Effect":"Allow","Resource":%s}]}}
                """.formatted(queueArn)), resources.at("/FnNightlyRole/Properties/Policies/1"));
        JsonNode madeId = mapper.readTree(queueArn).at("/Fn::GetAtt/0");
        if (!madeId.isMissingNode()) {
            assertEquals("AWS::SQS::Queue", resources.path(madeId.asString()).path("Type").asString());
        }
        assertFalse(resources.has("FnNightlyQueuePolicy"));
    }

    @Test
    void aScheduleV2EventWithARoleOfItsOwnGetsNoOther() {
        JsonNode resources = expandScheduleV2("{\"ScheduleExpression\":\"rate(1 minute)\",\"RoleArn\":\"ROLE\"}");

        assertEquals("ROLE", resources.at("/FnNightly/Properties/Target/RoleArn").asString());
        assertFalse(resources.has("FnNightlyRole"));
    }

    @Test
    void aScheduleV2EventOfAFunctionWithAnAliasReachesTheAlias() {
        JsonNode resources = expand(",\"AutoPublishAlias\":\"live\",\"Events\":{\"Nightly\":{\"Type\":\"ScheduleV2\","
                + "\"Properties\":{\"ScheduleExpression\":\"rate(1 minute)\"}}}", "");

        JsonNode alias = mapper.readTree("{\"Ref\":\"FnAliasLive\"}");
        assertEquals(alias, resources.at("/FnNightly/Properties/Target/Arn"));
        assertEquals(alias, resources.at("/FnNightlyRole/Properties/Policies/0/PolicyDocument/Statement/0/Resource"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "{} | Resource with id [FnNightly] is invalid. Missing required property 'ScheduleExpression'.",
        "{\"ScheduleExpression\":\"rate(1 minute)\",\"OmitName\":\"prd\"}"
                + " | Resource with id [FnNightly] is invalid. Type of property 'OmitName' is invalid.",
        "{\"ScheduleExpression\":\"rate(1 minute)\",\"OmitName\":true,\"Name\":\"n\"}"
                + " | Resource with id [Fn] is invalid. Event with id [FnNightly] is invalid. Name cannot be set when"
                + " OmitName is True",
        "{\"ScheduleExpression\":\"rate(1 minute)\",\"DeadLetterConfig\":{\"Type\":\"SNS\"}}"
                + " | Resource with id [Fn] is invalid. Event with id [FnNightly] is invalid. The only valid value for"
                + " 'Type' property of DeadLetterConfig is 'SQS'.",
    })
    void aScheduleV2EventIsRefusedAsSamRefusesIt(String eventProperties, String message) {
        assertEquals(message, assertThrows(AwsException.class, () -> expandScheduleV2(eventProperties)).getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "{\"Type\":\"AlexaSkill\"} | {}",
        "{\"Type\":\"AlexaSkill\",\"Properties\":{\"SkillId\":\"amzn1.ask.skill.1\"}}"
                + " | {\"EventSourceToken\":\"amzn1.ask.skill.1\"}",
        "{\"Type\":\"AlexaSkill\",\"Properties\":{\"SkillId\":{\"Ref\":\"Skill\"}}}"
                + " | {\"EventSourceToken\":{\"Ref\":\"Skill\"}}",
    })
    void anAlexaSkillEventLetsTheSkillInvokeTheFunction(String event, String token) {
        ObjectNode permission = (ObjectNode) mapper.readTree("""
                {"Action":"lambda:InvokeFunction","Principal":"alexa-appkit.amazon.com","FunctionName":{"Ref":"Fn"}}
                """);
        permission.setAll((ObjectNode) mapper.readTree(token));

        assertEquals(permission,
                expand(",\"Events\":{\"Ask\":" + event + "}", "").at("/FnAskPermission/Properties"));
    }

    @Test
    void anIotRuleEventMakesATopicRuleThatMayInvokeTheFunction() {
        JsonNode resources = expand(",\"Events\":{\"Telemetry\":{\"Type\":\"IoTRule\",\"Properties\":{"
                + "\"Sql\":\"SELECT * FROM 'topic/test'\",\"AwsIotSqlVersion\":\"beta\"}}}", "");

        assertEquals(mapper.readTree("""
                {"Type":"AWS::IoT::TopicRule","Properties":{"TopicRulePayload":{"Sql":"SELECT * FROM 'topic/test'",
                  "RuleDisabled":false,"Actions":[{"Lambda":{"FunctionArn":{"Fn::GetAtt":["Fn","Arn"]}}}],
                  "AwsIotSqlVersion":"beta"}}}
                """), resources.path("FnTelemetry"));
        assertEquals(mapper.readTree("""
                {"Type":"AWS::Lambda::Permission","Properties":{"Action":"lambda:InvokeFunction",
                  "Principal":"iot.amazonaws.com","SourceAccount":{"Fn::Sub":"${AWS::AccountId}"},
                  "SourceArn":{"Fn::Sub":["arn:${AWS::Partition}:iot:${AWS::Region}:${AWS::AccountId}:rule/${RuleName}",
                    {"RuleName":{"Ref":"FnTelemetry"}}]},"FunctionName":{"Ref":"Fn"}}}
                """), resources.path("FnTelemetryPermission"));
    }

    private static final String POOL = ",\"Pool\":{\"Type\":\"AWS::Cognito::UserPool\"}";

    private static String cognitoEvent(String name, String pool, String trigger) {
        return "\"" + name + "\":{\"Type\":\"Cognito\",\"Properties\":{\"UserPool\":{\"Ref\":" + pool + "},\"Trigger\":"
                + trigger + "}}";
    }

    @Test
    void cognitoEventsAreTriggersOfTheirUserPoolThatMayInvokeTheFunction() {
        JsonNode resources = expand(",\"Events\":{" + cognitoEvent("One", "\"Pool\"", "\"PreSignUp\"") + ","
                + cognitoEvent("Two", "\"Pool\"", "[\"DefineAuthChallenge\",\"VerifyAuthChallengeResponse\"]") + "}",
                ",\"Pool\":{\"Type\":\"AWS::Cognito::UserPool\",\"Properties\":{\"UserPoolName\":\"members\","
                        + "\"LambdaConfig\":{\"PostConfirmation\":\"given\"}}}");

        assertEquals(mapper.readTree("""
                {"UserPoolName":"members","LambdaConfig":{"PostConfirmation":"given",
                  "PreSignUp":{"Fn::GetAtt":["Fn","Arn"]},"DefineAuthChallenge":{"Fn::GetAtt":["Fn","Arn"]},
                  "VerifyAuthChallengeResponse":{"Fn::GetAtt":["Fn","Arn"]}}}
                """), resources.at("/Pool/Properties"));
        assertEquals(mapper.readTree("""
                {"Type":"AWS::Lambda::Permission","Properties":{"Action":"lambda:InvokeFunction",
                  "Principal":"cognito-idp.amazonaws.com","SourceArn":{"Fn::GetAtt":["Pool","Arn"]},
                  "FunctionName":{"Ref":"Fn"}}}
                """), resources.path("FnCognitoPermission"));
    }

    @Test
    void cognitoEventsOfTwoUserPoolsKeepThePermissionOfTheLastByName() {
        JsonNode resources = expand(",\"Events\":{" + cognitoEvent("Zeta", "\"Pool\"", "\"PreSignUp\"") + ","
                + cognitoEvent("Alpha", "\"Other\"", "\"PreSignUp\"") + "}",
                POOL + ",\"Other\":{\"Type\":\"AWS::Cognito::UserPool\"}");

        JsonNode function = mapper.readTree("{\"Fn::GetAtt\":[\"Fn\",\"Arn\"]}");
        assertEquals(function, resources.at("/Pool/Properties/LambdaConfig/PreSignUp"));
        assertEquals(function, resources.at("/Other/Properties/LambdaConfig/PreSignUp"));
        assertEquals(mapper.readTree("{\"Fn::GetAtt\":[\"Pool\",\"Arn\"]}"),
                resources.at("/FnCognitoPermission/Properties/SourceArn"));
    }

    @Test
    void iotRuleAndCognitoEventsOfAFunctionWithAnAliasReachTheAlias() {
        JsonNode resources = expand(",\"AutoPublishAlias\":\"live\",\"Events\":{"
                + cognitoEvent("One", "\"Pool\"", "\"PreSignUp\"")
                + ",\"Telemetry\":{\"Type\":\"IoTRule\",\"Properties\":{\"Sql\":\"SELECT 1\"}}}", POOL);

        JsonNode alias = mapper.readTree("{\"Ref\":\"FnAliasLive\"}");
        assertEquals(alias, resources.at("/Pool/Properties/LambdaConfig/PreSignUp"));
        assertEquals(alias, resources.at("/FnCognitoPermission/Properties/FunctionName"));
        assertEquals(alias,
                resources.at("/FnTelemetry/Properties/TopicRulePayload/Actions/0/Lambda/FunctionArn"));
        assertEquals(alias, resources.at("/FnTelemetryPermission/Properties/FunctionName"));
    }

    @Test
    void aCognitoEventDoesNotReplaceAPermissionOfTheTemplate() {
        assertEquals("Transforming resource with id [Fn] attempts to create a new resource with id "
                + "[FnCognitoPermission] and type \"AWS::Lambda::Permission\". A resource with that id already exists "
                + "within this template. Please use a different id for that resource.",
                assertThrows(AwsException.class, () -> expand(",\"Events\":{"
                        + cognitoEvent("One", "\"Pool\"", "\"PreSignUp\"") + "}",
                        POOL + ",\"FnCognitoPermission\":{\"Type\":\"AWS::Lambda::Permission\"}")).getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "\"Pool\" | [\"PreSignUp\",\"PreSignUp\"] | Resource with id [Fn] is invalid. Event with id [One] is invalid."
                + " Cognito trigger \"['PreSignUp', 'PreSignUp']\" defined multiple times.",
        "\"Given\" | \"PreSignUp\" | Resource with id [Fn] is invalid. Event with id [One] is invalid."
                + " Cognito trigger \"PreSignUp\" defined multiple times.",
        "\"Pool\" | {\"Fn::Join\":[\"\",[\"Pre\",\"SignUp\"]]} | Resource with id [FnOne] is invalid."
                + " Type of property 'Trigger' is invalid.",
        "\"Pool\" | null | Resource with id [FnOne] is invalid. Missing required property 'Trigger'.",
        "[\"NotAString\"] | \"PreSignUp\" | Resource with id [Fn] is invalid. Event with id [FnOne] is invalid."
                + " Ref in Userpool is not a string.",
        "\"Absent\" | \"PreSignUp\" | Resource with id [Fn] is invalid. Event with id [One] is invalid."
                + " Cognito events must reference a Cognito UserPool in the same template.",
        "\"Broken\" | \"PreSignUp\" | Resource with id [Broken] is invalid. Property 'LambdaConfig' should be a map.",
        "\"Topic\" | \"PreSignUp\" | Resource with id [Topic] is invalid. Resource has incorrect Type; expected"
                + " 'AWS::Cognito::UserPool', got 'AWS::SNS::Topic'",
    })
    void aCognitoEventIsRefusedAsSamRefusesIt(String pool, String trigger, String message) {
        String others = POOL + ",\"Topic\":{\"Type\":\"AWS::SNS::Topic\"}"
                + ",\"Given\":{\"Type\":\"AWS::Cognito::UserPool\",\"Properties\":{\"LambdaConfig\":{"
                + "\"PreSignUp\":\"a\"}}}"
                + ",\"Broken\":{\"Type\":\"AWS::Cognito::UserPool\",\"Properties\":{\"LambdaConfig\":[]}}";

        assertEquals(message, assertThrows(AwsException.class,
                () -> expand(",\"Events\":{" + cognitoEvent("One", pool, trigger) + "}", others)).getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "IoTRule | {} | Missing required property 'Sql'.",
        "IoTRule | {\"Sql\":[\"SELECT 1\"]} | Property 'Sql' should be a string.",
        "IoTRule | {\"Sql\":\"SELECT 1\",\"AwsIotSqlVersion\":1} | Property 'AwsIotSqlVersion' should be a string.",
        "Cognito | {\"Trigger\":\"PreSignUp\"} | Missing required property 'UserPool'.",
        "Cognito | {\"UserPool\":[\"Pool\"],\"Trigger\":\"PreSignUp\"} | Property 'UserPool' should be a string.",
        "Cognito | {\"UserPool\":1,\"Trigger\":\"PreSignUp\"} | Property 'UserPool' should be a string.",
        "AlexaSkill | {\"SkillId\":1} | Property 'SkillId' should be a string.",
    })
    void anEventsPropertiesAreRefusedAsSamRefusesThem(String type, String eventProperties, String message) {
        assertEquals("Resource with id [FnOne] is invalid. " + message, refused(",\"Events\":{\"One\":{\"Type\":\""
                + type + "\",\"Properties\":" + eventProperties + "}}").getMessage());
    }

    @Test
    void aRuleEventsDeadLetterQueueOfSamIsAQueueTheRuleMaySendTo() {
        JsonNode resources = expand(",\"Events\":{\"Nightly\":{\"Type\":\"EventBridgeRule\",\"Properties\":{"
                + "\"Pattern\":{\"source\":[\"aws.ec2\"]},\"DeadLetterConfig\":{\"Type\":\"SQS\"}}}}", "");

        assertEquals(mapper.readTree("{\"Arn\":{\"Fn::GetAtt\":[\"FnNightlyQueue\",\"Arn\"]}}"),
                resources.at("/FnNightly/Properties/Targets/0/DeadLetterConfig"));
        assertEquals("AWS::SQS::Queue", resources.at("/FnNightlyQueue/Type").asString());
        assertEquals(mapper.readTree("""
                {"PolicyDocument":{"Version":"2012-10-17","Statement":[{"Action":"sqs:SendMessage","Effect":"Allow",
                  "Principal":{"Service":"events.amazonaws.com"},"Resource":{"Fn::GetAtt":["FnNightlyQueue","Arn"]},
                  "Condition":{"ArnEquals":{"aws:SourceArn":{"Fn::GetAtt":["FnNightly","Arn"]}}}}]},
                 "Queues":[{"Ref":"FnNightlyQueue"}]}
                """), resources.at("/FnNightlyQueuePolicy/Properties"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "{\"Arn\":\"ARN\",\"Type\":\"SQS\"} | You can either define 'Arn' or 'Type' property of DeadLetterConfig.",
        "{\"Type\":\"SNS\"} | The only valid value for 'Type' property of DeadLetterConfig is 'SQS'.",
        "{\"QueueLogicalId\":\"Q\"} | No 'Arn' or 'Type' property provided for DeadLetterConfig.",
        "{\"Type\":\"SQS\",\"QueueLogicalId\":1} | QueueLogicalId must be a string",
    })
    void aRuleEventsDeadLetterQueueIsRefusedAsSamRefusesIt(String deadLetterConfig, String message) {
        assertEquals("Resource with id [Fn] is invalid. Event with id [FnOnTerminate] is invalid. " + message,
                refused(",\"Events\":{\"OnTerminate\":{\"Type\":\"EventBridgeRule\",\"Properties\":{"
                        + "\"Pattern\":{\"source\":[\"aws.ec2\"]},\"DeadLetterConfig\":" + deadLetterConfig + "}}}")
                        .getMessage());
    }

    @Test
    void aRuleEventGivenBothStateAndEnabledIsRefused() {
        assertEquals("Resource with id [Fn] is invalid. Event with id [OnTerminate] is invalid. State and Enabled "
                + "Properties cannot both be specified.", refused(",\"Events\":{\"OnTerminate\":{"
                + "\"Type\":\"EventBridgeRule\",\"Properties\":{\"State\":\"ENABLED\",\"Enabled\":false}}}")
                .getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "\"Active\" | aws | AWSXrayWriteOnlyAccess",
        "\"PassThrough\" | aws-cn | AWSXRayDaemonWriteAccess",
        "1 | aws | AWSXrayWriteOnlyAccess",
        "{\"Ref\":\"Mode\"} | aws | AWSXrayWriteOnlyAccess",
    })
    void aTracedFunctionsRoleGetsTheXRayPolicyOfItsPartition(String tracing, String partition, String policy) {
        JsonNode resources = processor.expandSamTemplate(mapper.readTree("""
                {"Transform":"AWS::Serverless-2016-10-31","Parameters":{"Mode":{"Type":"String","Default":"Active"}},
                 "Resources":{"Fn":{"Type":"AWS::Serverless::Function","Properties":{"CodeUri":"s3://b/k.zip",
                   "Handler":"index.handler","Runtime":"python3.13","Tracing":%s,"Policies":["AWSLambdaRole"]}}}}
                """.formatted(tracing)), Map.of(), partition).path("Resources");

        assertEquals(List.of(POLICY + "service-role/AWSLambdaBasicExecutionRole", POLICY + policy, "AWSLambdaRole"),
                managedPolicies(resources, "FnRole"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {"\"Disabled\"", "\"\"", "{\"Ref\":\"Mode\"}"})
    void aFunctionTracedNotOrDisabledGetsNoXRayPolicy(String tracing) {
        JsonNode resources = processor.expandSamTemplate(mapper.readTree("""
                {"Transform":"AWS::Serverless-2016-10-31","Parameters":{"Mode":{"Type":"String","Default":"Disabled"}},
                 "Resources":{"Fn":{"Type":"AWS::Serverless::Function","Properties":{"CodeUri":"s3://b/k.zip",
                   "Handler":"index.handler","Runtime":"python3.13","Tracing":%s}}}}
                """.formatted(tracing))).path("Resources");

        assertEquals(List.of(POLICY + "service-role/AWSLambdaBasicExecutionRole"),
                managedPolicies(resources, "FnRole"));
    }

    @Test
    void aTracedFunctionNeedsThePartitionOfItsStack() {
        assertThrows(IllegalStateException.class, () -> expand(",\"Tracing\":\"Active\"", ""));
    }

    @Test
    void aDurableFunctionInAVpcGetsTheirPoliciesInsteadOfTheBasicOne() {
        JsonNode resources = expand(",\"DurableConfig\":{\"ExecutionTimeout\":60},"
                + "\"VpcConfig\":{\"SubnetIds\":[\"subnet-1\"],\"SecurityGroupIds\":[\"sg-1\"]}", "");

        assertEquals(List.of(POLICY + "service-role/AWSLambdaBasicDurableExecutionRolePolicy",
                POLICY + "service-role/AWSLambdaVPCAccessExecutionRole"), managedPolicies(resources, "FnRole"));
    }

    @ParameterizedTest
    @CsvSource({"SQS, Queue, AWSLambdaSQSQueueExecutionRole", "Kinesis, Stream, AWSLambdaKinesisExecutionRole",
        "DynamoDB, Stream, AWSLambdaDynamoDBExecutionRole"})
    void aPullEventGivesTheRoleThePolicyOfItsType(String type, String source, String policy) {
        JsonNode resources = expand(",\"Events\":{\"Pull\":{\"Type\":\"" + type + "\",\"Properties\":{\""
                + source + "\":\"arn:aws:sqs:us-east-1:000000000000:q\"}},\"Again\":{\"Type\":\"" + type
                + "\",\"Properties\":{\"" + source + "\":\"arn:aws:sqs:us-east-1:000000000000:r\"}}}", "");

        assertEquals(List.of(POLICY + "service-role/AWSLambdaBasicExecutionRole", POLICY + "service-role/" + policy),
                managedPolicies(resources, "FnRole"));
    }

    @Test
    void anSnsEventsQueueGivesTheRoleTheSqsPolicy() {
        JsonNode resources = expand(",\"Events\":{\"Note\":{\"Type\":\"SNS\",\"Properties\":{"
                + "\"Topic\":\"arn:aws:sns:us-east-1:000000000000:t\",\"SqsSubscription\":true}}}", "");

        assertEquals(List.of(POLICY + "service-role/AWSLambdaBasicExecutionRole",
                POLICY + "service-role/AWSLambdaSQSQueueExecutionRole"), managedPolicies(resources, "FnRole"));
    }

    @Test
    void everyEventsPermissionIsFilledFromTheEventOrRefused() {
        JsonNode properties = mapper.readTree("{\"Topic\":{\"Ref\":\"T\"},\"SkillId\":\"amzn1.ask\"}");

        assertEquals(mapper.readTree("{\"Ref\":\"AWS::AccountId\"}"),
                SamPolicies.eventPermission("S3", "FnBucket", properties).path("SourceAccount"));
        assertEquals("amzn1.ask",
                SamPolicies.eventPermission("AlexaSkill", "FnSkill", properties).path("EventSourceToken").asString());
        JsonNode iot = SamPolicies.eventPermission("IoTRule", "FnRule", properties);
        assertEquals(mapper.readTree("""
                {"Fn::Sub":["arn:${AWS::Partition}:iot:${AWS::Region}:${AWS::AccountId}:rule/${RuleName}",
                  {"RuleName":{"Ref":"FnRule"}}]}
                """), iot.path("SourceArn"));
        assertEquals(mapper.readTree("{\"Fn::Sub\":\"${AWS::AccountId}\"}"), iot.path("SourceAccount"));
        assertFalse(SamPolicies.eventPermission("AlexaSkill", "FnSkill", mapper.readTree("{\"SkillId\":null}"))
                .has("EventSourceToken"));
        assertThrows(IllegalStateException.class,
                () -> SamPolicies.eventPermission("AlexaSkill", "FnSkill", mapper.readTree("{}")));
        assertThrows(IllegalStateException.class, () -> SamPolicies.eventPermission("Cognito", "FnPool", properties));
        assertThrows(IllegalStateException.class, () -> SamPolicies.eventPermission("Api", "FnGet", properties));
    }

    @Test
    void aQueuePolicyIsGivenEveryParameterItTakes() {
        assertThrows(IllegalStateException.class, () -> SamPolicies.queuePolicy(
                "sns_topic_send_message_role_policy", Map.of("topic_arn", mapper.readTree("\"t\""))));
        assertEquals(List.of("SQS", "SNS"), SamPolicies.deadLetterQueueTypes());
    }
}
