package io.floci.aws.services.scheduler;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.sns.SnsService;
import io.floci.aws.services.sns.model.Topic;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.services.sqs.model.Message;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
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
import software.amazon.awssdk.services.iam.IamClient;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.services.scheduler.SchedulerTestHarness.REGION;
import static io.floci.aws.services.scheduler.SchedulerTestHarness.deniedPattern;
import static io.floci.aws.services.scheduler.SchedulerTestHarness.queueArn;
import static io.floci.aws.services.scheduler.SchedulerTestHarness.uniqueName;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
        Role role = role(trust(SCHEDULER),
                "{\"Effect\":\"Allow\",\"Action\":\"sqs:SendMessage\",\"Resource\":\"" + queueArn(dlqName) + "\"}");
        Call call = call(action);

        harness.fireOnce(UNIVERSAL_PREFIX + action, role.arn(), call.input(), dlqName);

        Message record = deadLetter(dlqUrl);
        assertEquals(code, attribute(record, "ERROR_CODE"));
        assertEquals("0", attribute(record, "RETRY_ATTEMPTS"));
        String message = attribute(record, "ERROR_MESSAGE");
        assertTrue(message.matches(deniedPattern(role.name(), spelled, call.resource())), message);
    }

    @Test
    void roleAllowedToTag_tagsTheTopic() {
        Topic topic = snsService.createTopic(uniqueName("sched-uni-topic"), Map.of(), Map.of(), REGION);
        try {
            Role role = role(trust(SCHEDULER),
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
    void roleNotTrustingScheduler_callsNothingAndSendsNoDeadLetter() {
        Topic topic = snsService.createTopic(uniqueName("sched-uni-topic"), Map.of(), Map.of(), REGION);
        try {
            String dlqName = uniqueName("sched-uni-dlq");
            String dlqUrl = harness.createQueue(dlqName);
            Role role = role(trust("events.amazonaws.com"), "{\"Effect\":\"Allow\",\"Action\":\"*\",\"Resource\":\"*\"}");

            harness.fireOnce(UNIVERSAL_PREFIX + "sns:tagResource", role.arn(),
                    "{\"ResourceArn\":\"" + topic.getTopicArn() + "\",\"Tags\":[{\"Key\":\"k\",\"Value\":\"v\"}]}",
                    dlqName);

            assertEquals(0, sqsService.receiveMessage(dlqUrl, 10, 30, 0, REGION).size());
            assertEquals(Map.of(), snsService.listTagsForResource(topic.getTopicArn(), REGION));
        } finally {
            snsService.deleteTopic(topic.getTopicArn(), REGION);
        }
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
            case "lambda:invoke" -> new Call("{\"FunctionName\":\"" + id + "\"}",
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
            case "fis:startExperiment" -> new Call("{\"ExperimentTemplateId\":\"" + id + "\"}",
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
        String roleArn = iam.createRole(r -> r.roleName(roleName).assumeRolePolicyDocument(trustDocument))
                .role().arn();
        cleanup.register(() -> iam.deleteRole(r -> r.roleName(roleName)));
        String document = "{\"Version\":\"2012-10-17\",\"Statement\":[" + statements + "]}";
        iam.putRolePolicy(r -> r.roleName(roleName).policyName("run").policyDocument(document));
        cleanup.register(() -> iam.deleteRolePolicy(r -> r.roleName(roleName).policyName("run")));
        return new Role(roleName, roleArn);
    }

    private static String trust(String service) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":"
                + "{\"Service\":\"" + service + "\"},\"Action\":\"sts:AssumeRole\"}]}";
    }

    private Message deadLetter(String dlqUrl) {
        List<Message> messages = sqsService.receiveMessage(dlqUrl, 10, 30, 0, REGION);
        assertEquals(1, messages.size());
        return messages.getFirst();
    }

    private static String attribute(Message message, String name) {
        return message.getMessageAttributes().get(name).getStringValue();
    }
}
