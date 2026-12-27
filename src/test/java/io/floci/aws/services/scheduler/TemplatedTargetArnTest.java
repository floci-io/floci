package io.floci.aws.services.scheduler;

import io.floci.aws.core.common.AwsException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class TemplatedTargetArnTest {

    private static final String REGION = "us-east-1";
    private static final String BUS_V2 = "arn:aws:events:us-east-1:000000000000:event-busv2/b/a1b2c3d4e5f6g7h8i9j0k1l2m";

    @ParameterizedTest
    @ValueSource(strings = {"sqs:q_1-a", "sqs:q.fifo", "lambda:function:f.x", "lambda:function:f:1",
            "lambda:function:f:$LATEST", "sns:t", "states:stateMachine:m.x", "states:stateMachine:m:live",
            "events:event-bus/default", "events:event-bus/b.c", "kinesis:stream/s.x", "firehose:deliverystream/s",
            "ecs:cluster/c", "codepipeline:p.x@y", "sagemaker:pipeline/p"})
    void aResourceOfATargetServiceIsAccepted(String target) {
        assertDoesNotThrow(() -> TemplatedTargetArn.requireValid(arn(target), REGION));
    }

    @ParameterizedTest
    @ValueSource(strings = {"arn:aws:sqs:us-east-1:111122223333:q", "arn:aws-cn:sqs:us-east-1:000000000000:q", BUS_V2})
    void anotherAccountAnotherPartitionAndAV2BusAreAccepted(String targetArn) {
        assertDoesNotThrow(() -> TemplatedTargetArn.requireValid(targetArn, REGION));
    }

    @ParameterizedTest
    @ValueSource(strings = {"sqs:", "sqs:q.x", "sqs:q/x", "sqs:q-<aws.scheduler.attempt-number>", "lambda:f",
            "lambda:function:", "lambda:function:f:1:2", "lambda:function:f:a.b", "lambda:layer:l", "sns:t.x",
            "sns:t:0b6b2092-d7c9-4f14-84d1-d57ac8fab3ce", "states:stateMachine:m/x", "states:activity:a",
            "states:execution:m:e", "events:event-bus/", "events:event-bus/aws.partner/x.com/y", "events:rule/r",
            "events:event-busv2/b/abc", "kinesis:stream:s", "kinesis:stream/s/consumer/c:1", "firehose:stream/s",
            "ecs:cluster/c.x", "ecs:service/c/s", "codepipeline:p/x", "sagemaker:endpoint/e", "codebuild:project/p"})
    void aResourceThatIsNoTargetIsNotInTheCorrectFormat(String target) {
        assertWrongFormat(arn(target));
    }

    @ParameterizedTest
    @ValueSource(strings = {"x", "arn:aws:sqs", "arn:aws:sqs:us-east-1::q", "arn:aws:sqs:us-east-1:12:q",
            "arn:gcp:sqs:us-east-1:000000000000:q"})
    void aValueThatIsNoArnIsNotInTheCorrectFormat(String targetArn) {
        assertWrongFormat(targetArn);
    }

    @ParameterizedTest
    @CsvSource({"batch,us-east-1", "SQS,us-east-1", "batch,eu-west-1"})
    void aServiceWithoutATargetIsRefusedBeforeItsRegion(String service, String region) {
        assertRefused(service + " is not a supported service for a target.",
                "arn:aws:" + service + ":" + region + ":000000000000:x");
    }

    @ParameterizedTest
    @ValueSource(strings = {"arn:aws:lambda:eu-west-1:000000000000:function:f",
            "arn:aws:lambda:eu-west-1:000000000000:layer:l", "arn:aws:sqs::000000000000:q"})
    void anotherRegionIsRefusedBeforeTheResource(String targetArn) {
        assertRefused("The target ARN provided does not match the current region us-east-1.", targetArn);
    }

    @Test
    void aFifoTopicIsRefused() {
        assertRefused("SNS FIFO is not a supported service for a target.", arn("sns:t.fifo"));
    }

    private static String arn(String target) {
        String[] parts = target.split(":", 2);
        return "arn:aws:" + parts[0] + ":us-east-1:000000000000:" + parts[1];
    }

    private static void assertWrongFormat(String targetArn) {
        assertRefused("Parameter " + targetArn + " is not valid. Reason: Provided Arn is not in correct format.",
                targetArn);
    }

    private static void assertRefused(String message, String targetArn) {
        AwsException refused = assertThrows(AwsException.class,
                () -> TemplatedTargetArn.requireValid(targetArn, REGION));
        assertEquals("ValidationException", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
        assertEquals(message, refused.getMessage());
    }
}
