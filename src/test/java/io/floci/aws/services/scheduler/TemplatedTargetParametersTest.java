package io.floci.aws.services.scheduler;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.scheduler.model.EcsParameters;
import io.floci.aws.services.scheduler.model.EventBridgeParameters;
import io.floci.aws.services.scheduler.model.EventBridgePutEventsV2Parameters;
import io.floci.aws.services.scheduler.model.EventBridgePutRawEventsParameters;
import io.floci.aws.services.scheduler.model.KinesisParameters;
import io.floci.aws.services.scheduler.model.SageMakerPipelineParameters;
import io.floci.aws.services.scheduler.model.SqsParameters;
import io.floci.aws.services.scheduler.model.Target;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class TemplatedTargetParametersTest {

    private static final String V2_BUS = "events:event-busv2/b/a1b2c3d4e5f6g7h8i9j0k1l2m";
    private static final String CLUSTER = "arn:aws:ecs:us-east-1:000000000000:cluster/c";

    @ParameterizedTest
    @CsvSource({"lambda:function:f,", "sqs:q,", "sqs:q,Sqs", "sqs:q.fifo,SqsGroup", "sns:t,", "states:stateMachine:m,",
            "events:event-bus/default,", "events:event-bus/default,EventBridge", "kinesis:stream/s,",
            "kinesis:stream/s,Kinesis", "firehose:deliverystream/s,", "codepipeline:p,", "ecs:cluster/c,Ecs",
            "sagemaker:pipeline/p,SageMaker", V2_BUS + ",EventBridgePutEventsV2",
            V2_BUS + ",EventBridgePutRawEvents"})
    void aTargetTakesItsOwnParameters(String resource, String kinds) {
        assertDoesNotThrow(() -> TemplatedTargetParameters.requireValid(target(resource, kinds)));
    }

    @ParameterizedTest
    @CsvSource({"lambda:function:f,Ecs,EcsParameters", "lambda:function:f,EventBridge,EventBridgeParameters",
            "lambda:function:f,EventBridgePutEventsV2,EventBridgePutEventsV2Parameters",
            "lambda:function:f,EventBridgePutRawEvents,EventBridgePutRawEventsParameters",
            "lambda:function:f,Kinesis,KinesisParameters",
            "lambda:function:f,SageMaker,SageMakerPipelineParameters", "lambda:function:f,Sqs,SqsParameters",
            "kinesis:stream/s,Kinesis Sqs,SqsParameters", "ecs:cluster/c,Ecs Kinesis,KinesisParameters",
            "events:event-bus/default,EventBridgePutEventsV2,EventBridgePutEventsV2Parameters",
            V2_BUS + ",EventBridge,EventBridgeParameters", "sqs:q.fifo,Kinesis,KinesisParameters",
            "sns:t.fifo,Kinesis,KinesisParameters"})
    void parametersOfAnotherTargetAreRefused(String resource, String kinds, String refused) {
        assertRefused("Parameters " + refused + " not supported for the target.", target(resource, kinds));
    }

    @ParameterizedTest
    @CsvSource({"Sqs Ecs,EcsParameters", "Kinesis EventBridge,EventBridgeParameters",
            "Kinesis EventBridgePutRawEvents,EventBridgePutRawEventsParameters",
            "EventBridgePutRawEvents EventBridgePutEventsV2,EventBridgePutEventsV2Parameters",
            "EventBridgePutEventsV2 EventBridge,EventBridgeParameters", "Sqs SageMaker,SageMakerPipelineParameters"})
    void ofSeveralRefusedTheFirstByNameIsNamed(String kinds, String refused) {
        assertRefused("Parameters " + refused + " not supported for the target.",
                target("lambda:function:f", kinds));
    }

    @ParameterizedTest
    @CsvSource({"ecs:cluster/c,,EcsParameters", "ecs:cluster/c,Kinesis,EcsParameters",
            "sagemaker:pipeline/p,,SageMakerPipelineParameters", "sqs:q.fifo,,SqsParameters",
            V2_BUS + ",,EventBridgePutEventsV2Parameters or EventBridgePutRawEventsParameters"})
    void aTargetWithoutTheParametersItNeedsIsRefused(String resource, String kinds, String missing) {
        assertRefused("Parameters not valid due to the following reason: Parameters " + missing
                + " must be specified.", target(resource, kinds));
    }

    @ParameterizedTest
    @CsvSource({"sqs:q,SqsGroup", "sqs:q.fifo,Sqs"})
    void onlyAFifoQueueTakesAMessageGroupId(String resource, String kinds) {
        assertRefused("Parameters MessageGroupId not valid for the target.", target(resource, kinds));
    }

    @Test
    void aFifoTopicIsRefused() {
        assertRefused("SNS FIFO is not a supported service for a target.", target("sns:t.fifo", null));
    }

    @ParameterizedTest
    @ValueSource(strings = {"arn:aws:ecs:us-east-1:000000000000:task-definition/t",
            "arn:aws:ecs:us-east-1:000000000000:task-definition/t:0",
            "arn:aws:ecs:us-east-1:000000000000:task-definition/T_1-a:12"})
    void aTaskDefinitionMayNameNoRevision(String taskDefinitionArn) {
        assertDoesNotThrow(() -> TemplatedTargetParameters.requireValid(ecs(taskDefinitionArn)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"t:1", "arn:aws:ecs:us-east-1:000000000000:task-definition/t:x",
            "arn:aws:ecs:us-east-1:000000000000:task-definition/t.x:1",
            "arn:aws:ecs:us-east-1:000000000000:task-definition/a/b:1",
            "arn:aws:ecs:us-east-1:000000000000:task-definition/", "arn:aws:ecs:us-east-1:000000000000:cluster/c",
            "arn:aws:sqs:us-east-1:000000000000:task-definition/t:1",
            "arn:aws:ecs:us-east-1:000000000000:task-definition/<aws.scheduler.execution-id>"})
    void anotherValueIsNoTaskDefinition(String taskDefinitionArn) {
        assertRefused("Parameters TaskDefinitionArn not valid for the target.", ecs(taskDefinitionArn));
    }

    @ParameterizedTest
    @CsvSource({"arn:aws:ecs:eu-west-1:000000000000:task-definition/t:1,Region,region",
            "arn:aws:ecs:us-east-1:111122223333:task-definition/t:1,Account,account"})
    void aTaskDefinitionIsInTheRegionAndAccountOfItsCluster(String taskDefinitionArn, String subject, String object) {
        assertRefused(subject + " of " + CLUSTER + " does not match " + object + " of " + taskDefinitionArn + ".",
                ecs(taskDefinitionArn));
    }

    private static void assertRefused(String message, Target target) {
        AwsException refused = assertThrows(AwsException.class, () -> TemplatedTargetParameters.requireValid(target));
        assertEquals("ValidationException", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
        assertEquals(message, refused.getMessage());
    }

    private static Target ecs(String taskDefinitionArn) {
        Target target = new Target(CLUSTER, null, null, null);
        EcsParameters parameters = new EcsParameters();
        parameters.setTaskDefinitionArn(taskDefinitionArn);
        target.setEcsParameters(parameters);
        return target;
    }

    private static Target target(String resource, String kinds) {
        String[] parts = resource.split(":", 2);
        Target target = new Target("arn:aws:" + parts[0] + ":us-east-1:000000000000:" + parts[1], null, "{}", null);
        for (String kind : kinds == null ? new String[0] : kinds.split(" ")) {
            switch (kind) {
                case "Ecs" -> target.setEcsParameters(
                        ecs("arn:aws:ecs:us-east-1:000000000000:task-definition/t:1").getEcsParameters());
                case "EventBridge" -> target.setEventBridgeParameters(new EventBridgeParameters("d", "s"));
                case "EventBridgePutEventsV2" -> target.setEventBridgePutEventsV2Parameters(
                        new EventBridgePutEventsV2Parameters("d", "s"));
                case "EventBridgePutRawEvents" -> target.setEventBridgePutRawEventsParameters(
                        new EventBridgePutRawEventsParameters(null));
                case "Kinesis" -> target.setKinesisParameters(new KinesisParameters("k"));
                case "SageMaker" -> target.setSageMakerPipelineParameters(new SageMakerPipelineParameters(null));
                case "Sqs" -> target.setSqsParameters(new SqsParameters());
                case "SqsGroup" -> target.setSqsParameters(new SqsParameters("g"));
                default -> throw new IllegalArgumentException(kind);
            }
        }
        return target;
    }
}
