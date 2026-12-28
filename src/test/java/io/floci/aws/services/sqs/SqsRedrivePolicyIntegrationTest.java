package io.floci.aws.services.sqs;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static io.floci.aws.testing.SqsQueueAssertions.assertQueueAbsent;
import static io.floci.aws.testing.SqsRedrivePolicies.NOT_AN_ARN;
import static io.floci.aws.testing.SqsRedrivePolicies.NOT_A_JSON_MAP;
import static io.floci.aws.testing.SqsRedrivePolicies.NOT_A_QUEUE;
import static io.floci.aws.testing.SqsRedrivePolicies.OTHER_QUEUE_TYPE;
import static io.floci.aws.testing.SqsRedrivePolicies.countOutOfRange;
import static io.floci.aws.testing.SqsRedrivePolicies.redrivePolicy;
import static io.floci.aws.testing.SqsRedrivePolicies.redrivePolicyRefusal;
import static io.floci.aws.testing.SqsRedrivePolicies.storedRedrivePolicy;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/** SetQueueAttributes and CreateQueue refuse a broken RedrivePolicy, through the AWS SDK. */
@QuarkusTest
class SqsRedrivePolicyIntegrationTest {

    private final String unique = UUID.randomUUID().toString();
    private final List<String> queueUrls = new ArrayList<>();
    private SqsClient sqs;
    private String sourceUrl;
    private String dlqArn;

    @BeforeEach
    void createQueues() {
        sqs = AwsTestClients.create(SqsClient.builder(), "test", Region.US_EAST_1);
        sourceUrl = createQueue(unique + "-source", Map.of());
        dlqArn = queueArn(createQueue(unique + "-dlq", Map.of()));
    }

    @AfterEach
    void deleteQueues() {
        try {
            queueUrls.forEach(url -> sqs.deleteQueue(r -> r.queueUrl(url)));
        } finally {
            sqs.close();
        }
    }

    @Test
    void aBrokenPolicyIsRefused() {
        assertRefused("not-json", "InvalidAttributeValue", NOT_A_JSON_MAP);

        String tooMany = redrivePolicy(dlqArn, 1001);
        assertRefused(tooMany, "InvalidParameterValue", redrivePolicyRefusal(tooMany, countOutOfRange("1001")));

        String fifoDlqArn = queueArn(createQueue(unique + "-dlq.fifo", Map.of(QueueAttributeName.FIFO_QUEUE, "true")));
        String otherType = redrivePolicy(fifoDlqArn);
        assertRefused(otherType, "InvalidParameterValue", redrivePolicyRefusal(otherType, OTHER_QUEUE_TYPE));
    }

    @Test
    void aTargetThatIsNotAQueueArnIsRefused() {
        String topic = redrivePolicy("arn:aws:sns:us-east-1:000000000000:" + unique);
        assertRefused(topic, "InvalidParameterValue", redrivePolicyRefusal(topic, NOT_A_QUEUE));

        String queueUrl = redrivePolicy(sourceUrl);
        assertRefused(queueUrl, "InvalidParameterValue", redrivePolicyRefusal(queueUrl, NOT_AN_ARN));
    }

    @Test
    void anEmptyPolicyRemovesTheStoredOne() {
        setRedrivePolicy(redrivePolicy(dlqArn, 1000));
        assertEquals(storedRedrivePolicy(dlqArn, 1000), attributes(sourceUrl).get(QueueAttributeName.REDRIVE_POLICY));

        setRedrivePolicy("");
        assertFalse(attributes(sourceUrl).containsKey(QueueAttributeName.REDRIVE_POLICY));
    }

    @Test
    void aMaxReceiveCountSentAsAStringReadsBackAsANumber() {
        String policy = redrivePolicy(dlqArn, 3);
        String created = createQueue(unique + "-created", Map.of(QueueAttributeName.REDRIVE_POLICY, policy));
        setRedrivePolicy(policy);

        for (String url : List.of(created, sourceUrl)) {
            assertEquals(storedRedrivePolicy(dlqArn, 3), attributes(url).get(QueueAttributeName.REDRIVE_POLICY));
        }
        assertEquals(created, sqs.createQueue(r -> r.queueName(unique + "-created")
                .attributes(Map.of(QueueAttributeName.REDRIVE_POLICY, policy))).queueUrl());
    }

    private void assertRefused(String policy, String code, String message) {
        assertEquals(message, assertAwsError(code, 400, () -> setRedrivePolicy(policy))
                .awsErrorDetails().errorMessage());
        assertEquals(message, assertAwsError(code, 400, () -> createQueue(unique + "-refused",
                Map.of(QueueAttributeName.REDRIVE_POLICY, policy))).awsErrorDetails().errorMessage());
        assertQueueAbsent(unique + "-refused");
        assertFalse(attributes(sourceUrl).containsKey(QueueAttributeName.REDRIVE_POLICY));
    }

    private void setRedrivePolicy(String policy) {
        sqs.setQueueAttributes(r -> r.queueUrl(sourceUrl)
                .attributes(Map.of(QueueAttributeName.REDRIVE_POLICY, policy)));
    }

    private String createQueue(String name, Map<QueueAttributeName, String> attributes) {
        String url = sqs.createQueue(r -> r.queueName(name).attributes(attributes)).queueUrl();
        queueUrls.add(url);
        return url;
    }

    private String queueArn(String url) {
        return attributes(url).get(QueueAttributeName.QUEUE_ARN);
    }

    private Map<QueueAttributeName, String> attributes(String url) {
        return sqs.getQueueAttributes(r -> r.queueUrl(url).attributeNames(QueueAttributeName.ALL)).attributes();
    }
}
