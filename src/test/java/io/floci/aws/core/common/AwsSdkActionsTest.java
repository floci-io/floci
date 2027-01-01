package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class AwsSdkActionsTest {

    @ParameterizedTest
    @CsvSource({
            "sns,publish,sns:Publish",
            "sqs,sendMessage,sqs:SendMessage",
            "lambda,invoke,lambda:Invoke",
            "sfn,startExecution,states:StartExecution",
            "cloudwatch,putMetricData,cloudwatch:PutMetricData",
            "sns,tagResource,sns:TagResource",
            "batch,tagResource,batch:TagResource",
            "fis,tagResource,fis:TagResource",
            "fis,startExperiment,fis:StartExperiment",
            "cloudfront,createInvalidation,cloudfront:CreateInvalidation",
            "redshiftdata,executeStatement,redshift-data:ExecuteStatement",
            "redshiftdata,batchExecuteStatement,redshift-data:BatchExecuteStatement",
            "ecs,runTask,ecs:RunTask",
            "sagemakerruntime,invokeEndpoint,sagemaker:InvokeEndpoint"})
    void operationIsTheNamespaceAndTheCapitalizedAction(String service, String action, String operation) {
        assertEquals(operation, AwsSdkActions.operation(service, action));
    }

    @Test
    void operationOfAnUnknownServiceIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> AwsSdkActions.operation("nope", "run"));
    }
}
