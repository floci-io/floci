package io.floci.aws.services.scheduler;

import io.floci.aws.core.common.AwsException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.Set;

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
            "sqs,sqs:SendMessage,AccessDenied,403,sqs:sendmessage",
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

    /**
     * The templated targets of an EventBridge bus's namespace are three: EventBridge's, and a custom event bus's
     * PutEvents and PutRawEvents. The Scheduler guide lists the parameters member of a schedule's Target under each.
     */
    @ParameterizedTest
    @CsvSource({"events,EventBridgeParameters,eventbridge:putEvents",
        "events,EventBridgePutEventsV2Parameters,eventbridgev2:putEvents",
        "events,EventBridgePutRawEventsParameters,eventbridgev2:putRawEvents",
        "sqs,SqsParameters,sqs:sendMessage", "ecs,EcsParameters,ecs:runTask"})
    void templatedActionIsTheOneTheParametersMemberTheGuideListsUnderTheTargetBelongsTo(String targetService,
                                                                                         String member, String action) {
        assertEquals(action, UniversalTargetServices.templatedAction(targetService, member));
    }

    @ParameterizedTest
    @CsvSource({"events,SqsParameters", "events,EventBridge", "sqs,EventBridgeParameters", "nope,SqsParameters"})
    void templatedActionOfAMemberThatNamespaceHasNoTargetWithIsRefused(String targetService, String member) {
        assertThrows(IllegalArgumentException.class,
                () -> UniversalTargetServices.templatedAction(targetService, member));
    }

    @Test
    void theParametersOfAnEventBusDependOnItsKind() {
        assertEquals(Set.of("EventBridgeParameters"), UniversalTargetServices.templatedParameters("events", false));
        assertEquals(Set.of("EventBridgePutEventsV2Parameters", "EventBridgePutRawEventsParameters"),
                UniversalTargetServices.templatedParameters("events", true));
        assertEquals(Set.of("SqsParameters"), UniversalTargetServices.templatedParameters("sqs", false));
        assertEquals(Set.of(), UniversalTargetServices.templatedParameters("lambda", false));
    }

    @Test
    void deadLetterOperationIsTheActionTheGuideAllowsTheExecutionRole() {
        assertEquals("sqs:SendMessage", UniversalTargetServices.deadLetterOperation());
    }
}
