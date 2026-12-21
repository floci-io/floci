package io.floci.aws.services.s3;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.QueueConfiguration;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;

import java.util.Map;
import java.util.UUID;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class S3NotificationDeliveryIntegrationTest {

    @Test
    void queuePolicyMustStillAllowTheBucketAtDelivery() {
        String bucket = "delivery-" + UUID.randomUUID();
        try (S3Client s3 = AwsTestClients.create(S3Client.builder().forcePathStyle(true), "test", Region.US_EAST_1);
             SqsClient sqs = AwsTestClients.create(SqsClient.builder(), "test", Region.US_EAST_1)) {
            String url = sqs.createQueue(r -> r.queueName(bucket)).queueUrl();
            try {
                String arn = sqs.getQueueAttributes(r -> r.queueUrl(url).attributeNames(QueueAttributeName.QUEUE_ARN))
                        .attributes().get(QueueAttributeName.QUEUE_ARN);
                allowBucket(sqs, url, arn, bucket);
                s3.createBucket(r -> r.bucket(bucket));
                try {
                    s3.putBucketNotificationConfiguration(r -> r.bucket(bucket).notificationConfiguration(n ->
                            n.queueConfigurations(QueueConfiguration.builder().queueArn(arn)
                                    .eventsWithStrings("s3:ObjectCreated:*").build())));
                    assertThat(receive(sqs, url), containsString("s3:TestEvent"));
                    s3.putObject(r -> r.bucket(bucket).key("allowed"), RequestBody.fromString("first"));
                    assertThat(receive(sqs, url), containsString("allowed"));
                    allowBucket(sqs, url, arn, bucket + "-other");
                    S3Exception denied = assertThrows(S3Exception.class, () ->
                            s3.putBucketNotificationConfiguration(r -> r.bucket(bucket).notificationConfiguration(n ->
                                    n.queueConfigurations(QueueConfiguration.builder().queueArn(arn)
                                            .eventsWithStrings("s3:ObjectRemoved:*").build()))));
                    assertEquals(400, denied.statusCode());
                    assertEquals("InvalidArgument", denied.awsErrorDetails().errorCode());
                    assertEquals("Unable to validate the following destination configurations",
                            denied.awsErrorDetails().errorMessage());
                    assertEquals("s3:ObjectCreated:*", s3.getBucketNotificationConfiguration(r -> r.bucket(bucket))
                            .queueConfigurations().getFirst().eventsAsStrings().getFirst());
                    s3.putObject(r -> r.bucket(bucket).key("blocked"), RequestBody.fromString("second"));
                    assertTrue(sqs.receiveMessage(r -> r.queueUrl(url)).messages().isEmpty());
                } finally {
                    s3.deleteObject(r -> r.bucket(bucket).key("allowed"));
                    s3.deleteObject(r -> r.bucket(bucket).key("blocked"));
                    s3.deleteBucket(r -> r.bucket(bucket));
                }
            } finally {
                sqs.deleteQueue(r -> r.queueUrl(url));
            }
        }
    }

    private static String receive(SqsClient sqs, String url) {
        return sqs.receiveMessage(r -> r.queueUrl(url)).messages().getFirst().body();
    }

    private static void allowBucket(SqsClient sqs, String url, String arn, String bucket) {
        String policy = S3NotificationPolicies.allowBucket("sqs:SendMessage", arn, bucket, "000000000000");
        sqs.setQueueAttributes(r -> r.queueUrl(url).attributes(Map.of(QueueAttributeName.POLICY, policy)));
    }
}
