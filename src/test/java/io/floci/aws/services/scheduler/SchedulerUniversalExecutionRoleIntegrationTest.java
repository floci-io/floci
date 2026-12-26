package io.floci.aws.services.scheduler;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.redshift.model.Endpoint;
import io.floci.aws.services.redshiftserverless.RedshiftServerlessRuntime;
import io.floci.aws.services.scheduler.model.FlexibleTimeWindow;
import io.floci.aws.services.scheduler.model.ScheduleRequest;
import io.floci.aws.services.scheduler.model.Target;
import io.floci.aws.services.sns.SnsService;
import io.floci.aws.services.sns.model.Topic;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.services.sqs.model.Message;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.redshiftserverless.RedshiftServerlessClient;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.services.scheduler.SchedulerTestHarness.REGION;
import static io.floci.aws.services.scheduler.SchedulerTestHarness.attribute;
import static io.floci.aws.services.scheduler.SchedulerTestHarness.createRole;
import static io.floci.aws.services.scheduler.SchedulerTestHarness.deniedPattern;
import static io.floci.aws.services.scheduler.SchedulerTestHarness.queueArn;
import static io.floci.aws.services.scheduler.SchedulerTestHarness.trust;
import static io.floci.aws.services.scheduler.SchedulerTestHarness.uniqueName;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.when;

@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class SchedulerUniversalExecutionRoleIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String SCHEDULER = "scheduler.amazonaws.com";
    private static final String UNIVERSAL_PREFIX = "arn:aws:scheduler:::aws-sdk:";

    private static IamClient iam;

    @Inject
    ScheduleInvoker scheduleInvoker;

    @Inject
    SchedulerService schedulerService;

    @Inject
    SqsService sqsService;

    @Inject
    SnsService snsService;

    @Inject
    EmulatorConfig config;

    @InjectMock
    RedshiftServerlessRuntime runtime;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private SchedulerTestHarness harness;

    @BeforeEach
    void openClients() {
        harness = new SchedulerTestHarness(schedulerService, scheduleInvoker, sqsService, config);
        if (iam == null) {
            iam = AwsTestClients.create(IamClient.builder(), ACCOUNT, Region.AWS_GLOBAL);
        }
    }

    @AfterEach
    void cleanUpSchedules() {
        harness.cleanUp();
    }

    @AfterAll
    static void closeClients() {
        iam.close();
    }

    private record Role(String name, String arn) {
    }

    private record Call(String input, String resource) {
    }

    @ParameterizedTest
    @CsvSource({
            "sns:publish,AuthorizationError,SNS:Publish",
            "sns:tagResource,AuthorizationError,SNS:TagResource",
            "sqs:sendMessage,AccessDenied,sqs:sendmessage",
            "lambda:invoke,AccessDeniedException,lambda:InvokeFunction",
            "sfn:startExecution,AccessDeniedException,states:StartExecution",
            "cloudwatch:putMetricData,AccessDenied,cloudwatch:PutMetricData",
            "batch:tagResource,AccessDeniedException,batch:TagResource",
            "fis:tagResource,AccessDeniedException,fis:TagResource",
            "fis:startExperiment,AccessDeniedException,fis:StartExperiment",
            "cloudfront:createInvalidation,AccessDenied,cloudfront:CreateInvalidation",
            "redshiftdata:executeStatement,AccessDeniedException,redshift-data:ExecuteStatement"})
    void roleWithoutThePermission_failsWithTheServicesAccessDenied(String action, String code, String spelled) {
        String dlqName = uniqueName("sched-uni-dlq");
        String dlqUrl = harness.createQueue(dlqName);
        Role role = role(trust(SCHEDULER, null),
                "{\"Effect\":\"Allow\",\"Action\":\"sqs:SendMessage\",\"Resource\":\"" + queueArn(dlqName) + "\"}");
        Call call = call(action);

        harness.fireOnce(UNIVERSAL_PREFIX + action, role.arn(), call.input(), dlqName);

        Message record = harness.deadLetter(dlqUrl);
        assertEquals(code, attribute(record, "ERROR_CODE"));
        assertEquals("0", attribute(record, "RETRY_ATTEMPTS"));
        String message = attribute(record, "ERROR_MESSAGE");
        assertTrue(message.matches(deniedPattern(role.name(), spelled, call.resource())), message);
    }

    @ParameterizedTest
    @CsvSource({"dynamodb:PutItem,true", "dynamodb:GetItem,false"})
    void actionCalledThroughItsWireProtocol_isDecidedByTheRolesPolicy(String allowed, boolean written) {
        String table = uniqueName("sched-uni-table");
        String tableArn = "arn:aws:dynamodb:us-east-1:" + ACCOUNT + ":table/" + table;
        String dlqName = uniqueName("sched-uni-dlq");
        String dlqUrl = harness.createQueue(dlqName);
        try (DynamoDbClient dynamoDb = AwsTestClients.create(DynamoDbClient.builder(), ACCOUNT, Region.of(REGION))) {
            dynamoDb.createTable(r -> r.tableName(table).billingMode(BillingMode.PAY_PER_REQUEST)
                    .attributeDefinitions(a -> a.attributeName("id").attributeType(ScalarAttributeType.S))
                    .keySchema(k -> k.attributeName("id").keyType(KeyType.HASH)));
            try {
                Role role = role(trust(SCHEDULER, null),
                        "{\"Effect\":\"Allow\",\"Action\":\"" + allowed + "\",\"Resource\":\"" + tableArn + "\"},"
                                + "{\"Effect\":\"Allow\",\"Action\":\"sqs:SendMessage\",\"Resource\":\"*\"}");

                harness.fireOnce(UNIVERSAL_PREFIX + "dynamodb:putItem", role.arn(),
                        "{\"TableName\":\"" + table + "\",\"Item\":{\"id\":{\"S\":\"a\"}}}", dlqName);

                assertEquals(written, dynamoDb.getItem(r -> r.tableName(table)
                        .key(Map.of("id", AttributeValue.fromS("a")))).hasItem());
                List<Message> deadLetters = sqsService.receiveMessage(dlqUrl, 10, 30, 0, REGION);
                assertEquals(written ? 0 : 1, deadLetters.size());
                if (!written) {
                    assertEquals("AccessDeniedException", attribute(deadLetters.getFirst(), "ERROR_CODE"));
                    String message = attribute(deadLetters.getFirst(), "ERROR_MESSAGE");
                    assertTrue(message.matches(deniedPattern(role.name(), "dynamodb:PutItem", tableArn)), message);
                }
            } finally {
                dynamoDb.deleteTable(r -> r.tableName(table));
            }
        }
    }

    @Test
    void roleAllowedToTag_tagsTheTopic() {
        Topic topic = snsService.createTopic(uniqueName("sched-uni-topic"), Map.of(), Map.of(), REGION);
        try {
            Role role = role(trust(SCHEDULER, null),
                    "{\"Effect\":\"Allow\",\"Action\":\"sns:TagResource\",\"Resource\":\"*\"}");

            harness.fireOnce(UNIVERSAL_PREFIX + "sns:tagResource", role.arn(),
                    "{\"ResourceArn\":\"" + topic.getTopicArn() + "\",\"Tags\":[{\"Key\":\"k\",\"Value\":\"v\"}]}",
                    null);

            assertEquals("v", snsService.listTagsForResource(topic.getTopicArn(), REGION).get("k"));
        } finally {
            snsService.deleteTopic(topic.getTopicArn(), REGION);
        }
    }

    @Test
    void roleAllowedOnItsOwnWorkgroup_reachesTheDataApiInAnotherAccount() {
        String other = "111111111111";
        when(runtime.start(any(String.class), any(String.class), any(String.class), any(String.class),
                any(String.class), any(String.class), any(Endpoint.class), anyBoolean(), any()))
                .thenReturn(new RedshiftServerlessRuntime.Backend("127.0.0.1", 55432));
        String name = uniqueName("sched-wg");
        try (IamClient otherIam = AwsTestClients.create(IamClient.builder(), other, Region.AWS_GLOBAL);
             RedshiftServerlessClient serverless =
                     AwsTestClients.create(RedshiftServerlessClient.builder(), other, Region.of(REGION))) {
            serverless.createNamespace(r -> r.namespaceName(name + "-ns").adminUsername("admin")
                    .adminUserPassword("Secret123!"));
            cleanup.register(() -> serverless.deleteNamespace(r -> r.namespaceName(name + "-ns")));
            String workgroupArn = serverless.createWorkgroup(r -> r.workgroupName(name)
                    .namespaceName(name + "-ns")).workgroup().workgroupArn();
            cleanup.register(() -> serverless.deleteWorkgroup(r -> r.workgroupName(name)));

            String roleName = "sched-uni-role-" + UUID.randomUUID().toString().substring(0, 8);
            String roleArn = createRole(otherIam, cleanup, roleName, trust(SCHEDULER, null),
                    "{\"Effect\":\"Allow\",\"Action\":\"redshift-data:ExecuteStatement\",\"Resource\":\""
                            + workgroupArn + "\"},"
                            + "{\"Effect\":\"Allow\",\"Action\":\"sqs:SendMessage\",\"Resource\":\"*\"}");

            String dlqName = uniqueName("sched-uni-dlq");
            String dlqUrl = RequestScopes.callAs(other, REGION,
                    () -> sqsService.createQueue(dlqName, Map.of(), REGION).getQueueUrl());
            cleanup.register(() -> RequestScopes.runAs(other, REGION, () -> sqsService.deleteQueue(dlqUrl, REGION)));

            String scheduleName = harness.fireOnce(other, UNIVERSAL_PREFIX + "redshiftdata:executeStatement",
                    roleArn, "{\"WorkgroupName\":\"" + name + "\",\"Database\":\"dev\",\"Sql\":\"select 1\"}",
                    dlqName);
            cleanup.register(() -> RequestScopes.runAs(other, REGION,
                    () -> schedulerService.deleteSchedule(scheduleName, null, REGION)));

            List<Message> deadLetters = RequestScopes.callAs(other, REGION,
                    () -> sqsService.receiveMessage(dlqUrl, 10, 30, 0, REGION));
            assertEquals(List.of(), deadLetters.stream()
                    .map(message -> attribute(message, "ERROR_CODE") + ": " + attribute(message, "ERROR_MESSAGE"))
                    .toList());
        }
    }

    @Test
    void roleNotTrustingScheduler_callsNothingAndSendsNoDeadLetter() {
        Topic topic = snsService.createTopic(uniqueName("sched-uni-topic"), Map.of(), Map.of(), REGION);
        try {
            String dlqName = uniqueName("sched-uni-dlq");
            String dlqUrl = harness.createQueue(dlqName);
            Role role = role(trust(SCHEDULER, null), "{\"Effect\":\"Allow\",\"Action\":\"*\",\"Resource\":\"*\"}");

            harness.fireOnce(ACCOUNT, UNIVERSAL_PREFIX + "sns:tagResource", role.arn(),
                    "{\"ResourceArn\":\"" + topic.getTopicArn() + "\",\"Tags\":[{\"Key\":\"k\",\"Value\":\"v\"}]}",
                    dlqName, () -> iam.updateAssumeRolePolicy(r -> r.roleName(role.name())
                            .policyDocument(trust("events.amazonaws.com", null))));

            assertEquals(0, sqsService.receiveMessage(dlqUrl, 10, 30, 0, REGION).size());
            assertEquals(Map.of(), snsService.listTagsForResource(topic.getTopicArn(), REGION));
        } finally {
            snsService.deleteTopic(topic.getTopicArn(), REGION);
        }
    }

    @Test
    void roleSchedulerCannotAssume_isRefusedOnCreateAndUpdate() {
        String allowAll = "{\"Effect\":\"Allow\",\"Action\":\"*\",\"Resource\":\"*\"}";
        Role trusting = role(trust(SCHEDULER, null), allowAll);
        Role notTrusting = role(trust("events.amazonaws.com", null), allowAll);
        Role ofAnotherGroup = role(trust(SCHEDULER, sourceArn("schedule-group/other")), allowAll);
        Role ofAnotherAccount = role(trust(SCHEDULER, "{\"StringEquals\":{\"aws:SourceAccount\":\"111122223333\"}}"),
                allowAll);
        String missing = "arn:aws:iam::" + ACCOUNT + ":role/" + uniqueName("sched-uni-missing");
        String name = uniqueName("sched-uni-role");
        Role ofTheSchedule = role(trust(SCHEDULER, sourceArn("schedule/default/" + name)), allowAll);

        for (String roleArn : List.of(notTrusting.arn(), ofAnotherGroup.arn(), ofAnotherAccount.arn(),
                ofTheSchedule.arn(), missing)) {
            assertCannotAssume(assertThrows(AwsException.class,
                    () -> schedulerService.createSchedule(scheduleNaming(name, roleArn), REGION)));
        }
        schedulerService.createSchedule(scheduleNaming(name, trusting.arn()), REGION);
        harness.trackSchedule(name);
        for (String roleArn : List.of(notTrusting.arn(), missing)) {
            assertCannotAssume(assertThrows(AwsException.class,
                    () -> schedulerService.createSchedule(scheduleNaming(name, roleArn), REGION)));
            assertCannotAssume(assertThrows(AwsException.class,
                    () -> schedulerService.updateSchedule(scheduleNaming(name, roleArn), REGION)));
        }
        assertEquals(trusting.arn(), schedulerService.getSchedule(name, null, REGION).getTarget().getRoleArn());

        Role ofTheGroup = role(trust(SCHEDULER, "{\"StringEquals\":{\"aws:SourceAccount\":\"" + ACCOUNT
                + "\",\"aws:SourceArn\":\"arn:aws:scheduler:us-east-1:" + ACCOUNT + ":schedule-group/default\"}}"),
                allowAll);
        schedulerService.updateSchedule(scheduleNaming(name, ofTheGroup.arn()), REGION);
        assertEquals(ofTheGroup.arn(), schedulerService.getSchedule(name, null, REGION).getTarget().getRoleArn());
    }

    @Test
    void roleThatLosesItsTrust_isNotCheckedByAnUpdateThatKeepsIt() {
        Role role = role(trust(SCHEDULER, null), "{\"Effect\":\"Allow\",\"Action\":\"*\",\"Resource\":\"*\"}");
        String name = uniqueName("sched-uni-kept");
        schedulerService.createSchedule(scheduleNaming(name, role.arn()), REGION);
        harness.trackSchedule(name);
        iam.updateAssumeRolePolicy(r -> r.roleName(role.name())
                .policyDocument(trust("events.amazonaws.com", null)));

        ScheduleRequest paused = scheduleNaming(name, role.arn());
        paused.setState("DISABLED");
        schedulerService.updateSchedule(paused, REGION);

        assertEquals("DISABLED", schedulerService.getSchedule(name, null, REGION).getState());
        assertCannotAssume(assertThrows(AwsException.class, () -> schedulerService.createSchedule(
                scheduleNaming(uniqueName("sched-uni-new"), role.arn()), REGION)));
    }

    private static String sourceArn(String resource) {
        return "{\"StringEquals\":{\"aws:SourceArn\":\"arn:aws:scheduler:us-east-1:" + ACCOUNT + ":" + resource
                + "\"}}";
    }

    private static void assertCannotAssume(AwsException refusal) {
        assertEquals("ValidationException", refusal.getErrorCode());
        assertEquals(400, refusal.getHttpStatus());
        assertEquals("The execution role you provide must allow AWS EventBridge Scheduler to assume the role.",
                refusal.getMessage());
    }

    private static ScheduleRequest scheduleNaming(String name, String roleArn) {
        ScheduleRequest request = new ScheduleRequest();
        request.setName(name);
        request.setScheduleExpression("rate(1 hour)");
        request.setFlexibleTimeWindow(new FlexibleTimeWindow("OFF", null));
        request.setTarget(new Target("arn:aws:sqs:us-east-1:" + ACCOUNT + ":sched-uni-none", roleArn, null, null));
        return request;
    }

    private Call call(String action) {
        String id = uniqueName("res");
        String topicArn = "arn:aws:sns:us-east-1:" + ACCOUNT + ":" + id;
        return switch (action) {
            case "sns:publish" -> new Call("{\"TopicArn\":\"" + topicArn + "\",\"Message\":\"m\"}", topicArn);
            case "sns:tagResource" -> new Call("{\"ResourceArn\":\"" + topicArn
                    + "\",\"Tags\":[{\"Key\":\"k\",\"Value\":\"v\"}]}", topicArn);
            case "sqs:sendMessage" -> {
                String queueName = uniqueName("sched-uni-target");
                String queueUrl = harness.createQueue(queueName);
                yield new Call("{\"QueueUrl\":\"" + queueUrl + "\",\"MessageBody\":\"m\"}", queueArn(queueName));
            }
            case "lambda:invoke" -> new Call("{\"FunctionName\":\"" + id + "\",\"InvocationType\":\"Event\"}",
                    "arn:aws:lambda:us-east-1:" + ACCOUNT + ":function:" + id);
            case "sfn:startExecution" -> {
                String arn = "arn:aws:states:us-east-1:" + ACCOUNT + ":stateMachine:" + id;
                yield new Call("{\"StateMachineArn\":\"" + arn + "\"}", arn);
            }
            case "cloudwatch:putMetricData" -> new Call("{\"Namespace\":\"n\",\"MetricData\":[]}", "*");
            case "batch:tagResource" -> {
                String arn = "arn:aws:batch:us-east-1:" + ACCOUNT + ":compute-environment/" + id;
                yield new Call("{\"ResourceArn\":\"" + arn + "\",\"Tags\":{\"k\":\"v\"}}", arn);
            }
            case "fis:tagResource" -> {
                String arn = "arn:aws:fis:us-east-1:" + ACCOUNT + ":experiment-template/" + id;
                yield new Call("{\"ResourceArn\":\"" + arn + "\",\"Tags\":{\"k\":\"v\"}}", arn);
            }
            case "fis:startExperiment" -> new Call("{\"ClientToken\":\"t\",\"ExperimentTemplateId\":\"" + id + "\"}",
                    "arn:aws:fis:us-east-1:" + ACCOUNT + ":experiment/*");
            case "cloudfront:createInvalidation" -> new Call("{\"DistributionId\":\"" + id
                    + "\",\"InvalidationBatch\":{\"CallerReference\":\"r\",\"Paths\":{\"Quantity\":1,"
                    + "\"Items\":[\"/a\"]}}}", "arn:aws:cloudfront::" + ACCOUNT + ":distribution/" + id);
            case "redshiftdata:executeStatement" -> new Call("{\"ClusterIdentifier\":\"" + id
                    + "\",\"Database\":\"dev\",\"DbUser\":\"u\",\"Sql\":\"select 1\"}",
                    "arn:aws:redshift:us-east-1:" + ACCOUNT + ":cluster:" + id);
            default -> throw new IllegalArgumentException(action);
        };
    }

    private Role role(String trustDocument, String statements) {
        String roleName = "sched-uni-role-" + UUID.randomUUID().toString().substring(0, 8);
        return new Role(roleName, createRole(iam, cleanup, roleName, trustDocument, statements));
    }
}
