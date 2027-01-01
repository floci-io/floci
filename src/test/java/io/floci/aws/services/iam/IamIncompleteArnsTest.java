package io.floci.aws.services.iam;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.iam.model.CallerContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class IamIncompleteArnsTest {

    private static final String QUEUE = "arn:aws:sqs:us-east-1:111122223333:orders";
    private static final String READ_QUEUE = "sqs:GetQueueAttributes";

    private final IamPolicyEvaluator evaluator = new IamPolicyEvaluator(JacksonConfig.jsonMapper());

    private static String allow(String element, String resource) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"sqs:*\",\""
                + element + "\":\"" + resource + "\"}]}";
    }

    private static String allowAll() {
        return allow("Resource", "*");
    }

    @ParameterizedTest
    @CsvSource({
        "arn:aws:sqs, arn:aws:sqs:*:*:*",
        "arn:aws:ssm:*, arn:aws:ssm:*:*:*",
        "'arn:${aws:partition}:sqs', 'arn:${aws:partition}:sqs:*:*:*'",
        "arn:aws:s3:::bucket, arn:aws:s3:::bucket",
        "'arn:aws:s3:::${aws:username}', 'arn:aws:s3:::${aws:username}'",
        "*, *",
    })
    void anIncompleteArnIsCompletedWithTheFillInEachFieldItLacks(String pattern, String completed) {
        assertEquals(completed, IamIncompleteArns.completed(pattern));
    }

    @Test
    void anIdentityPolicyNamingAnIncompleteArnGrantsAsCompleted() {
        assertEquals(Decision.ALLOW,
                evaluator.evaluate(List.of(allow("Resource", "arn:aws:sqs")), READ_QUEUE, QUEUE));
        assertEquals(Decision.DENY,
                evaluator.evaluate(List.of(allow("NotResource", "arn:aws:sqs")), READ_QUEUE, QUEUE));
    }

    @Test
    void aManagedSessionPolicyAndABoundaryAreCompletedAndAnInlineSessionPolicyIsNot() {
        CallerContext managed = CallerContext.of(List.of(allowAll()))
                .withManagedSessionPolicies(List.of(allow("Resource", "arn:aws:sqs")));
        CallerContext inline = new CallerContext(List.of(allowAll()), allow("Resource", "arn:aws:sqs"), null, null,
                null, null, List.of());
        CallerContext bounded = CallerContext.of(List.of(allowAll()))
                .withBoundaryPolicy(allow("Resource", "arn:aws:sqs"));

        assertEquals(Decision.ALLOW, evaluator.evaluate(managed, null, READ_QUEUE, QUEUE, null));
        assertEquals(Decision.DENY, evaluator.evaluate(inline, null, READ_QUEUE, QUEUE, null));
        assertEquals(Decision.ALLOW, evaluator.evaluate(bounded, null, READ_QUEUE, QUEUE, null));
    }

    @Test
    void aServiceControlPolicyKeepsAnIncompleteArnAsWritten() {
        CallerContext scp = CallerContext.of(List.of(allowAll()))
                .withScpLevels(List.of(List.of(allow("Resource", "arn:aws:sqs"))));

        assertEquals(Decision.DENY, evaluator.evaluate(scp, null, READ_QUEUE, QUEUE, null));
    }

    @Test
    void anOperationRefusingAnIncompleteArnAnswersTheMessageAwsRecordsOfIt() {
        AwsException federation = assertThrows(AwsException.class, () -> IamIncompleteArns.checkSessionPolicy(
                "GetFederationToken", allow("Resource", "arn:aws:sqs")));
        AwsException webIdentity = assertThrows(AwsException.class, () -> IamIncompleteArns.checkSessionPolicy(
                "AssumeRoleWithWebIdentity", allow("NotResource", "arn:aws:ssm:*")));

        assertEquals("MalformedPolicyDocument", federation.getErrorCode());
        assertEquals(400, federation.getHttpStatus());
        assertEquals("The following resources are invalid : arn:aws:sqs", federation.getMessage());
        assertEquals("The following resources are invalid. They must be either '*' or an arn pattern: arn:aws:ssm:*",
                webIdentity.getMessage());
    }

    @Test
    void anOperationTheGuideNamesWithNoRecordedMessageAnswersTheCodeAlone() {
        AwsException refused = assertThrows(AwsException.class, () -> IamIncompleteArns.checkSessionPolicy(
                "AssumeRole", allow("Resource", "arn:aws:sqs")));

        assertEquals("MalformedPolicyDocument", refused.getErrorCode());
        assertNull(refused.getMessage());
    }

    @Test
    void aCompleteArnOrAnOperationNotRefusingOneIsLeftAlone() {
        assertDoesNotThrow(() -> IamIncompleteArns.checkSessionPolicy("AssumeRole", allow("Resource", QUEUE)));
        assertDoesNotThrow(() -> IamIncompleteArns.checkSessionPolicy("GetSessionToken",
                allow("Resource", "arn:aws:sqs")));
        assertDoesNotThrow(() -> IamIncompleteArns.checkSessionPolicy("AssumeRole", "not json"));
    }
}
