package io.floci.aws.services.scheduler;

import io.floci.aws.core.common.AwsException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class UniversalTargetServicesTest {

    private static final String DENIED = "User: r is not authorized to perform: %1$s on resource: x "
            + "because no identity-based policy allows the %1$s action";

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
            "ecs,runTask,ecs:RunTask"})
    void operationIsTheNamespaceAndTheCapitalizedAction(String service, String action, String operation) {
        assertEquals(operation, UniversalTargetServices.operation(service, action));
    }

    @Test
    void operationOfAnUnknownServiceIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> UniversalTargetServices.operation("nope", "run"));
    }

    @ParameterizedTest
    @CsvSource({
            "sns,sns:Publish,AuthorizationError,403,SNS:Publish",
            "sqs,sqs:SendMessage,AccessDenied,400,sqs:sendmessage",
            "cloudwatch,cloudwatch:PutMetricData,AccessDenied,400,cloudwatch:PutMetricData",
            "cloudfront,cloudfront:CreateInvalidation,AccessDenied,403,cloudfront:CreateInvalidation",
            "lambda,lambda:Invoke,AccessDeniedException,400,lambda:Invoke"})
    void accessDeniedHasTheServicesCodeStatusAndSpelling(String service, String operation, String code, int status,
                                                         String spelled) {
        AwsException failure = UniversalTargetServices.accessDenied(service, DENIED.formatted(operation));

        assertEquals(code, failure.getErrorCode());
        assertEquals(status, failure.getHttpStatus());
        assertEquals(DENIED.formatted(spelled), failure.getMessage());
    }

    @Test
    void accessDeniedOfAnUnknownServiceIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> UniversalTargetServices.accessDenied("nope", "x"));
    }

    @ParameterizedTest
    @CsvSource({"ecs,ecs:runTask", "states,sfn:startExecution", "firehose,firehose:putRecord"})
    void templatedActionIsTheOneOperationOfTheTargetsService(String targetService, String action) {
        assertEquals(action, UniversalTargetServices.templatedAction(targetService));
    }

    @ParameterizedTest
    @CsvSource({"events", "nope"})
    void templatedActionWithNoneOrSeveralIsRefused(String targetService) {
        assertThrows(IllegalArgumentException.class, () -> UniversalTargetServices.templatedAction(targetService));
    }
}
