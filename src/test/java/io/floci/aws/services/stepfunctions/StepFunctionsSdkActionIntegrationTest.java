package io.floci.aws.services.stepfunctions;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.StepFunctionsTestClient;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Tasks of {@code aws-sdk:} actions Step Functions has no code of its own for. */
@QuarkusTest
class StepFunctionsSdkActionIntegrationTest {

    private static final String ACCOUNT = "000000000495";
    private static final String ROLE = "arn:aws:iam::" + ACCOUNT + ":role/sdk-action";
    private static final String TIMESTAMP = "\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(\\.\\d{3})?Z";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    @TestHTTPResource
    URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    private StepFunctionsTestClient client() {
        return new StepFunctionsTestClient(baseUri.getPort(), cleanup);
    }

    private void deleteAfterwards(String signingName, String target, Map<String, ?> body) {
        cleanup.register(() -> client().json(ACCOUNT, signingName, target, "application/x-amz-json-1.1", body)
                .then().statusCode(200));
    }

    private void callAfterwards(String api, String parameters) {
        cleanup.register(() -> assertDoesNotThrow(() -> output(api, parameters)));
    }

    private Response run(String api, String parameters, String input) throws Exception {
        return run("{'StartAt':'Call','States':{'Call':{'Type':'Task','Resource':'arn:aws:states:::aws-sdk:" + api
                + "','Parameters':" + parameters + ",'End':true}}}", input);
    }

    private Response run(String definition, String input) throws Exception {
        StepFunctionsTestClient sfn = client();
        String machine = sfn.createMachineNamed(ACCOUNT, "sdk-action-" + UUID.randomUUID(),
                definition.replace('\'', '"'), "STANDARD", ROLE);
        return sfn.terminal(ACCOUNT, sfn.start(ACCOUNT, machine, input.replace('\'', '"')), 20);
    }

    /** The members of a task that waits 10 seconds for a message of an empty queue. */
    private String longPoll() {
        String name = "sdk-action-" + UUID.randomUUID();
        String url = client().json(ACCOUNT, "sqs", "AmazonSQS.CreateQueue", "application/x-amz-json-1.0",
                Map.of("QueueName", name)).then().statusCode(200).extract().path("QueueUrl");
        cleanup.register(() -> client().json(ACCOUNT, "sqs", "AmazonSQS.DeleteQueue", "application/x-amz-json-1.0",
                Map.of("QueueUrl", url)).then().statusCode(200));
        return "'Type':'Task','Resource':'arn:aws:states:::aws-sdk:sqs:receiveMessage','End':true,"
                + "'Parameters':{'QueueUrl':'" + url + "','WaitTimeSeconds':10}";
    }

    private List<JsonNode> events(Response completed, String type) throws Exception {
        return client().eventsOfType(ACCOUNT, completed.jsonPath().getString("executionArn"), type);
    }

    private JsonNode output(String api, String parameters) throws Exception {
        Response completed = run(api, parameters, "{}");
        assertEquals("SUCCEEDED", completed.jsonPath().getString("status"), completed.asString());
        return MAPPER.readTree(completed.jsonPath().getString("output"));
    }

    @Test
    void anActionWithoutAnOutput_givesAnEmptyObjectAndTakesEffect() throws Exception {
        String group = "sdk-action-" + UUID.randomUUID();
        deleteAfterwards("logs", "Logs_20140328.DeleteLogGroup", Map.of("logGroupName", group));

        assertEquals("{}", output("cloudwatchlogs:createLogGroup", "{'LogGroupName':'" + group + "'}").toString());
        JsonNode found = output("cloudwatchlogs:describeLogGroups", "{'LogGroupNamePrefix':'" + group + "'}")
                .path("LogGroups").path(0);
        assertEquals(group, found.path("LogGroupName").stringValue());
        assertTrue(found.path("CreationTime").isIntegralNumber(), found.toString());
    }

    @Test
    void aTimestampAndABlob_areText() throws Exception {
        JsonNode key = output("kms:createKey", "{'Description':'d'}").path("KeyMetadata");
        deleteAfterwards("kms", "TrentService.ScheduleKeyDeletion",
                Map.of("KeyId", key.path("KeyId").stringValue(), "PendingWindowInDays", 7));

        assertTrue(key.path("CreationDate").stringValue("").matches(TIMESTAMP), key.toString());
        assertTrue(output("kms:generateRandom", "{'NumberOfBytes':4}").path("Plaintext").isString());
    }

    @Test
    void anObjectForATextMember_isStoredAsItsJsonText() throws Exception {
        String name = "sdk-action-" + UUID.randomUUID();
        deleteAfterwards("secretsmanager", "secretsmanager.DeleteSecret",
                Map.of("SecretId", name, "ForceDeleteWithoutRecovery", true));
        output("secretsmanager:createSecret", "{'Name':'" + name + "','SecretString':{'a':1}}");

        assertEquals("{\"a\":1}", output("secretsmanager:getSecretValue", "{'SecretId':'" + name + "'}")
                .path("SecretString").stringValue());
    }

    @Test
    void anActionOfStepFunctionsItself_isCalledToo() throws Exception {
        assertTrue(output("sfn:listStateMachines", "{}").path("StateMachines").path(0).path("CreationDate")
                .stringValue("").matches(TIMESTAMP));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '\0', value = {
            "kms:describeKey|{'KeyId':'alias/none'}|Kms.NotFoundException|Kms",
            "ssm:getParameter|{'Name':'/none'}|Ssm.ParameterNotFoundException|Ssm",
            "cloudwatchlogs:describeLogStreams|{'LogGroupName':'/none'}|CloudWatchLogs.ResourceNotFoundException|CloudWatchLogs",
            "ecs:listTasks|{'Cluster':'none'}|Ecs.ClusterNotFoundException|Ecs",
            "kinesis:describeStream|{'StreamName':'none'}|Kinesis.ResourceNotFoundException|Kinesis",
            "sqs:getQueueUrl|{'QueueName':'none'}|Sqs.QueueDoesNotExistException|Sqs",
            "sfn:describeStateMachine|{'StateMachineArn':'arn:aws:states:us-east-1:000000000495:stateMachine:none'}|Sfn.StateMachineDoesNotExistException|Sfn",
    })
    void anErrorOfTheService_hasTheNameAndTheMessageOfTheSdk(String api, String parameters, String error,
                                                             String service) throws Exception {
        Response completed = run(api, parameters, "{}");

        assertEquals(error, completed.jsonPath().getString("error"), completed.asString());
        assertTrue(completed.jsonPath().getString("cause").matches(".+ \\(Service: " + service
                + ", Status Code: 400, Request ID: [\\w-]+(, Extended Request ID: \\S+)?\\) \\(SDK Attempt Count: 1\\)"),
                completed.asString());
    }

    @Test
    void aQueryAnswer_hasTheNamesAndTypesOfTheSdk() throws Exception {
        String name = "sdk-action-" + UUID.randomUUID();
        output("iam:createRole", "{'RoleName':'" + name + "','AssumeRolePolicyDocument':"
                + "{'Version':'2012-10-17','Statement':{'Effect':'Allow','Action':'sts:AssumeRole',"
                + "'Principal':{'Service':'ec2.amazonaws.com'}}}}");
        callAfterwards("iam:deleteRole", "{'RoleName':'" + name + "'}");
        JsonNode role = output("iam:getRole", "{'RoleName':'" + name + "'}").path("Role");

        assertEquals("arn:aws:iam::" + ACCOUNT + ":role/" + name, role.path("Arn").stringValue());
        assertTrue(role.path("CreateDate").stringValue("").matches(TIMESTAMP), role.toString());
        assertEquals(3600, role.path("MaxSessionDuration").intValue());
    }

    @Test
    void anEc2Answer_hasTheNamesAndTypesOfTheSdk() throws Exception {
        String vpc = output("ec2:createVpc", "{'CidrBlock':'10.0.0.0/16'}").path("Vpc").path("VpcId").stringValue();
        callAfterwards("ec2:deleteVpc", "{'VpcId':'" + vpc + "'}");
        JsonNode found = output("ec2:describeVpcs", "{'VpcIds':['" + vpc + "']}").path("Vpcs").path(0);

        assertEquals("10.0.0.0/16", found.path("CidrBlock").stringValue());
        assertTrue(found.path("IsDefault").isBoolean(), found.toString());
    }

    @Test
    void aRestJsonAnswer_hasTheNamesAndTypesOfTheSdk() throws Exception {
        String api = output("apigateway:createRestApi", "{'Name':'sdk-action'}").path("Id").stringValue();
        callAfterwards("apigateway:deleteRestApi", "{'RestApiId':'" + api + "'}");
        JsonNode found = output("apigateway:getRestApi", "{'RestApiId':'" + api + "'}");

        assertEquals("sdk-action", found.path("Name").stringValue());
        assertTrue(found.path("CreatedDate").stringValue("").matches(TIMESTAMP), found.toString());
    }

    @Test
    void aCborAnswer_hasTheNamesAndTypesOfTheSdk() throws Exception {
        String name = "sdk-action-" + UUID.randomUUID();
        JsonNode bus = output("eventbridgev2:createEventBus", "{'Name':'" + name + "'}");
        callAfterwards("eventbridgev2:deleteEventBus", "{'EventBusArn':'" + bus.path("EventBusArn").stringValue() + "'}");
        Response again = run("eventbridgev2:createEventBus", "{'Name':'" + name + "'}", "{}");

        assertEquals(name, bus.path("Name").stringValue());
        assertTrue(bus.path("CreationTime").stringValue("").matches(TIMESTAMP), bus.toString());
        assertEquals("EventBridgeV2.ResourceAlreadyExistsException", again.jsonPath().getString("error"));
        assertTrue(again.jsonPath().getString("cause").matches(
                "Resource already exists \\(Service: EventBridgeV2, Status Code: 409, Request ID: [\\w-]{8,}\\) "
                        + "\\(SDK Attempt Count: 1\\)"), again.asString());
    }

    @Test
    void aRestXmlAnswer_hasTheNamesAndTypesOfTheSdk() throws Exception {
        String bucket = "sdk-action-" + UUID.randomUUID();
        output("s3:createBucket", "{'Bucket':'" + bucket + "'}");
        callAfterwards("s3:deleteBucket", "{'Bucket':'" + bucket + "'}");
        output("s3:putObject", "{'Bucket':'" + bucket + "','Key':'k','Body':{'a':1}}");
        callAfterwards("s3:deleteObject", "{'Bucket':'" + bucket + "','Key':'k'}");
        JsonNode listed = output("s3:listObjectsV2", "{'Bucket':'" + bucket + "'}").path("Contents").path(0);
        JsonNode object = output("s3:getObject", "{'Bucket':'" + bucket + "','Key':'k'}");
        Response missing = run("s3:headObject", "{'Bucket':'" + bucket + "','Key':'none'}", "{}");

        assertEquals("k", listed.path("Key").stringValue());
        assertEquals(7, listed.path("Size").intValue());
        assertEquals("{\"a\":1}", object.path("Body").stringValue());
        assertTrue(object.path("LastModified").stringValue("").matches(TIMESTAMP), object.toString());
        assertEquals("S3.NoSuchKeyException", missing.jsonPath().getString("error"));
        assertTrue(missing.jsonPath().getString("cause").startsWith("(Service: S3, Status Code: 404, Request ID: "),
                missing.asString());
    }

    @Test
    void anIdOfARoute53Answer_isTakenByTheNextTask() throws Exception {
        String id = output("route53:createHostedZone", "{'Name':'sdk-action.example.com','CallerReference':'"
                + UUID.randomUUID() + "'}").path("HostedZone").path("Id").stringValue();
        callAfterwards("route53:deleteHostedZone", "{'Id':'" + id + "'}");

        assertEquals("sdk-action.example.com.", output("route53:getHostedZone", "{'Id':'" + id + "'}")
                .path("HostedZone").path("Name").stringValue());
    }

    @Test
    void aCloudFormationAnswer_hasTheNamesAndTypesOfTheSdk() throws Exception {
        String name = "sdk-action-" + UUID.randomUUID();
        output("cloudformation:createStack", "{'StackName':'" + name + "','Tags':[{'Key':'team','Value':'data'}],"
                + "'TemplateBody':'{Resources: {Handle: {Type: AWS::CloudFormation::WaitConditionHandle}}}'}");
        callAfterwards("cloudformation:deleteStack", "{'StackName':'" + name + "'}");
        JsonNode stack = output("cloudformation:describeStacks", "{'StackName':'" + name + "'}").path("Stacks").path(0);

        assertEquals(name, stack.path("StackName").stringValue());
        assertEquals("false", stack.path("EnableTerminationProtection").toString());
        assertEquals("[{\"Key\":\"team\",\"Value\":\"data\"}]", stack.path("Tags").toString());
        assertTrue(stack.path("CreationTime").stringValue("").matches(TIMESTAMP), stack.toString());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '\0', value = {
            "route53:getHostedZone|{'Id':'ZNONE'}|Route53.NoSuchHostedZoneException|Route53|404",
            "s3:getObject|{'Bucket':'sdk-action-none','Key':'k'}|S3.NoSuchBucketException|S3|404",
            "lambda:invoke|{'FunctionName':'none','InvocationType':'DryRun'}|Lambda.ResourceNotFoundException|Lambda|404",
            "scheduler:getSchedule|{'Name':'none'}|Scheduler.ResourceNotFoundException|Scheduler|404",
            "iam:getRole|{'RoleName':'none'}|Iam.NoSuchEntityException|Iam|404",
            "ec2:describeVpcs|{'VpcIds':['vpc-0123456789abcdef0']}|Ec2.Ec2Exception|Ec2|400",
            "sns:getTopicAttributes|{'TopicArn':'arn:aws:sns:us-east-1:000000000495:none'}|Sns.NotFoundException|Sns|404",
            "cloudformation:describeStacks|{'StackName':'none'}|CloudFormation.CloudFormationException|CloudFormation|400",
            "cloudformation:describeStackSet|{'StackSetName':'none'}|CloudFormation.StackSetNotFoundException|CloudFormation|404",
    })
    void anErrorOfAnyProtocol_hasTheNameAndTheMessageOfTheSdk(String api, String parameters, String error,
                                                              String service, int statusCode) throws Exception {
        Response completed = run(api, parameters, "{}");

        assertEquals(error, completed.jsonPath().getString("error"), completed.asString());
        assertTrue(completed.jsonPath().getString("cause").matches(".+ \\(Service: " + service + ", Status Code: "
                + statusCode + ", Request ID: [\\w-]{8,}(, Extended Request ID: \\S+)?\\) \\(SDK Attempt Count: 1\\)"),
                completed.asString());
    }

    @Test
    void aParameterOfTheWrongType_failsTheExecution() throws Exception {
        Response completed = run("cloudwatchlogs:describeLogGroups", "{'Limit.$':'$.n'}", "{'n':'5'}");

        assertEquals("States.Runtime", completed.jsonPath().getString("error"), completed.asString());
        assertTrue(completed.jsonPath().getString("cause").endsWith("The Parameters '{\"Limit\":\"5\"}' could not be "
                + "used to start the Task: [The value for the field 'Limit' must be an INTEGER]"), completed.asString());
    }

    @Test
    void aCallLongerThanItsTask_timesTheTaskOut() throws Exception {
        Response completed = run("{'StartAt':'Call','States':{'Call':{" + longPoll() + ",'TimeoutSeconds':1}}}", "{}");

        assertEquals("FAILED", completed.jsonPath().getString("status"), completed.asString());
        assertEquals("States.Timeout", completed.jsonPath().getString("error"), completed.asString());
        assertNull(completed.jsonPath().getString("cause"), completed.asString());
        assertEquals("receiveMessage", events(completed, "TaskTimedOut").getFirst()
                .path("taskTimedOutEventDetails").path("resource").stringValue());
    }

    @Test
    void aCallLongerThanItsExecution_timesTheExecutionOut() throws Exception {
        Response completed = run("{'StartAt':'Call','TimeoutSeconds':1,'States':{'Call':{" + longPoll() + "}}}", "{}");

        assertEquals("TIMED_OUT", completed.jsonPath().getString("status"), completed.asString());
        assertEquals(List.of(), events(completed, "TaskTimedOut"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"codedeploy:getDeploymentInstance", "globalaccelerator:listAccelerators"})
    void anActionStepFunctionsDoesNotHave_isNotSupported(String api) throws Exception {
        assertEquals("Unsupported resource: arn:aws:states:::aws-sdk:" + api,
                run(api, "{}", "{}").jsonPath().getString("cause"));
    }

    @Test
    void anActionTheServiceDoesNotHave_isNotSupported() throws Exception {
        Response completed = run("kms:nope", "{}", "{}");

        assertEquals("States.TaskFailed", completed.jsonPath().getString("error"), completed.asString());
        assertEquals("Unsupported resource: arn:aws:states:::aws-sdk:kms:nope",
                completed.jsonPath().getString("cause"));
    }
}
