package io.floci.aws.services.cloudcontrol;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestChecks;
import io.floci.aws.services.cloudcontrol.CloudControlHandlerRequests.Account;
import io.floci.aws.services.cloudcontrol.CloudControlHandlerRequests.ArnMember;
import io.floci.aws.services.cloudcontrol.CloudControlHandlerRequests.HandlerRequest;
import io.floci.aws.services.cloudcontrol.CloudControlHandlerRequests.TagChange;
import io.floci.aws.services.cloudformation.CfnHandlerPermissions.Handler;
import io.floci.aws.services.cloudformation.provisioners.ApiGatewayRoutingRuleCfnProvisioner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class CloudControlHandlerRequestsTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "111111111111";

    @Test
    void routingRuleHandlersUseApiGatewayCallsAndPrivateDomainIdentifiers() {
        Map.of(Handler.CREATE, "CreateRoutingRule", Handler.READ, "GetRoutingRule", Handler.UPDATE, "PutRoutingRule",
                Handler.DELETE, "DeleteRoutingRule", Handler.LIST, "ListRoutingRules").forEach((handler, call) ->
                assertEquals("apigateway:" + call, CloudControlHandlerRequests
                        .of(ApiGatewayRoutingRuleCfnProvisioner.TYPE, handler).orElseThrow().call()));
        String domain = "arn:aws:apigateway:us-east-1:" + ACCOUNT + ":/domainnames/example.com+private";
        assertEquals(Map.of("DomainName", "example.com+private"),
                ApiGatewayRoutingRuleCfnProvisioner.requestMembers(REGION, domain, null));
        assertEquals(Map.of("DomainName", "example.com+private", "RoutingRuleId", "abc"),
                ApiGatewayRoutingRuleCfnProvisioner.requestMembers(REGION, null, domain + "/routingrules/abc"));
    }

    @Test
    void aHandlerHasTheCallItMakesAndThePropertiesNamingItsResource() {
        assertEquals(Optional.of(new HandlerRequest("s3:CreateBucket", Map.of("Bucket", "BucketName"), Map.of(),
                List.of("BucketName"), List.of("BucketName"), null)), CloudControlHandlerRequests.of("AWS::S3::Bucket", Handler.CREATE));
        assertEquals(Optional.of(new HandlerRequest("sqs:DeleteQueue", Map.of("QueueUrl", "QueueUrl"), Map.of(),
                List.of(), List.of("QueueUrl"), "Sqs")), CloudControlHandlerRequests.of("AWS::SQS::Queue", Handler.DELETE));
    }

    @Test
    void anUpdateChangingTagsMakesTheTaggingCallOfEachSide() {
        HandlerRequest tag = CloudControlHandlerRequests.tagging("AWS::SQS::Queue", TagChange.TAG).orElseThrow()
                .request();
        assertEquals("sqs:TagQueue", tag.call());
        assertEquals(Map.of("QueueUrl", "QueueUrl"), tag.members());
        assertEquals("sqs:UntagQueue", CloudControlHandlerRequests.tagging("AWS::SQS::Queue", TagChange.UNTAG)
                .orElseThrow().request().call());

        CloudControlHandlerRequests.TaggingRequest untag = CloudControlHandlerRequests
                .tagging("AWS::DynamoDB::Table", TagChange.UNTAG).orElseThrow();
        assertEquals("dynamodb:UntagResource", untag.request().call());
        assertEquals(Map.of("ResourceArn", new ArnMember("table", Map.of("TableName", "TableName"))), untag.arns());
        assertEquals(Map.of("ResourceArn", "TopicArn"), CloudControlHandlerRequests
                .tagging("AWS::SNS::Topic", TagChange.TAG).orElseThrow().request().members());
        assertEquals(Optional.empty(), CloudControlHandlerRequests.tagging("AWS::SSM::Parameter", TagChange.TAG));
    }

    @Test
    void aTypeWhoseHandlerAccountsForAWithheldCallHasItsClientAndStatus() {
        assertEquals(Optional.of(new Account("CloudWatchLogs", 400)), CloudControlHandlerRequests.account(
                "AWS::Logs::LogStream"));
        assertEquals(Optional.empty(), CloudControlHandlerRequests.account("AWS::SQS::Queue"));
    }

    @Test
    void aCreateHasTheMembersItsConditionKeysReadAndTheNameARequestMaySet() {
        assertEquals(Map.of("AlarmActions", "AlarmActions"),
                CloudControlHandlerRequests.of("AWS::CloudWatch::Alarm", Handler.CREATE).orElseThrow().conditions());
        assertEquals(Map.of("name", "StateMachineName"), CloudControlHandlerRequests
                .of("AWS::StepFunctions::StateMachine", Handler.CREATE).orElseThrow().members());
        assertEquals(List.of("LogStreamName"),
                CloudControlHandlerRequests.of("AWS::Logs::LogStream", Handler.CREATE).orElseThrow().generated());
    }

    @Test
    void aHandlerThatMakesSeveralCallsOrIsNotPublishedHasNone() {
        assertEquals(Optional.empty(), CloudControlHandlerRequests.of("AWS::Kinesis::Stream", Handler.CREATE));
        assertEquals(Optional.empty(), CloudControlHandlerRequests.of("AWS::EC2::VPC", Handler.CREATE));
    }

    @ParameterizedTest
    @CsvSource({
            "AWS::S3::Bucket, CREATE, arn:aws:s3:::v",
            "AWS::S3::Bucket, DELETE, arn:aws:s3:::v",
            "AWS::SQS::Queue, CREATE, arn:aws:sqs:us-east-1:111111111111:v",
            "AWS::SNS::Topic, CREATE, arn:aws:sns:us-east-1:111111111111:v",
            "AWS::SSM::Parameter, CREATE, arn:aws:ssm:us-east-1:111111111111:parameter/v",
            "AWS::SSM::Parameter, DELETE, arn:aws:ssm:us-east-1:111111111111:parameter/v",
            "AWS::DynamoDB::Table, CREATE, arn:aws:dynamodb:us-east-1:111111111111:table/v",
            "AWS::DynamoDB::Table, DELETE, arn:aws:dynamodb:us-east-1:111111111111:table/v",
            "AWS::CloudWatch::Alarm, CREATE, arn:aws:cloudwatch:us-east-1:111111111111:alarm:v",
            "AWS::CloudWatch::Alarm, DELETE, arn:aws:cloudwatch:us-east-1:111111111111:alarm:v",
            "AWS::Logs::LogGroup, CREATE, arn:aws:logs:us-east-1:111111111111:log-group:v",
            "AWS::Logs::LogStream, CREATE, arn:aws:logs:us-east-1:111111111111:log-group:v:log-stream:v",
            "AWS::Logs::LogGroup, LIST, *",
            "AWS::Logs::LogStream, LIST, arn:aws:logs:us-east-1:111111111111:log-group:v",
            "AWS::Logs::Destination, CREATE, arn:aws:logs:us-east-1:111111111111:destination:v",
            "AWS::Scheduler::ScheduleGroup, CREATE, arn:aws:scheduler:us-east-1:111111111111:schedule-group/v",
            "AWS::StepFunctions::StateMachine, CREATE, arn:aws:states:us-east-1:111111111111:stateMachine:v",
            "AWS::AppConfig::Application, CREATE, *"})
    void aRequestIsCheckedOnTheResourceItsPropertiesName(String type, Handler handler, String resource) {
        assertEquals(List.of(resource), checkedResources(type, handler));
    }

    @Test
    void aRequestNamingAResourceInsideAnotherIsCheckedOnBoth() {
        String application = "arn:aws:appconfig:us-east-1:111111111111:application/v";

        assertEquals(List.of(application, application + "/environment/v"),
                checkedResources("AWS::AppConfig::Environment", Handler.DELETE));
    }

    /** The resources the handler's call is checked on, each member of the request being {@code v}. */
    private static List<String> checkedResources(String type, Handler handler) {
        HandlerRequest request = CloudControlHandlerRequests.of(type, handler).orElseThrow();
        ObjectNode body = JacksonConfig.jsonMapper().createObjectNode();
        for (String member : request.members().keySet()) {
            if (member.endsWith("[]")) {
                body.putArray(member.substring(0, member.length() - 2)).add("v");
            } else {
                body.put(member, "v");
            }
        }

        List<RequestChecks.Check> checks = RequestChecks.of(request.call(), body, "aws", REGION, ACCOUNT, null);
        for (RequestChecks.Check check : checks) {
            assertEquals(request.call(), check.action());
        }
        return checks.stream().map(RequestChecks.Check::resource).toList();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{}",
            "{\"types\": {\"AWS::Test::Thing\": {\"operations\": {}, \"identifier\": [\"Id\"]}}}",
            "{\"types\": {\"AWS::Test::Thing\": {\"operations\": {\"create\": {\"call\": \"test:Create\", "
                    + "\"members\": {}}}}}}",
            "{\"types\": {\"AWS::Test::Thing\": {\"identifier\": [\"Id\"], \"operations\": {\"invoke\": "
                    + "{\"call\": \"test:Create\", \"members\": {}}}}}}",
            "{\"types\": {\"AWS::Test::Thing\": {\"identifier\": [\"Id\"], \"operations\": {\"create\": "
                    + "{\"call\": \"Create\", \"members\": {}}}}}}",
            "{\"types\": {\"AWS::Test::Thing\": {\"identifier\": [\"Id\"], \"operations\": {\"create\": "
                    + "{\"call\": \"test:Create\"}}}}}",
            "{\"types\": {\"AWS::Test::Thing\": {\"identifier\": [\"Id\"], \"operations\": {\"create\": "
                    + "{\"call\": \"test:Create\", \"members\": {\"Name\": 1}}}}}}"})
    void aMalformedTableFailsToLoad(String table) {
        assertThrows(IllegalStateException.class, () -> CloudControlHandlerRequests.vendored(
                new ByteArrayInputStream(table.getBytes(StandardCharsets.UTF_8))));
    }
}
