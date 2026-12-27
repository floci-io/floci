package io.floci.aws.services.scheduler;

import io.floci.aws.services.firehose.FirehoseService;
import io.floci.aws.services.scheduler.model.KinesisParameters;
import io.floci.aws.services.scheduler.model.Target;
import io.floci.aws.services.sqs.model.Message;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.firehose.FirehoseClient;
import software.amazon.awssdk.services.kinesis.KinesisClient;
import software.amazon.awssdk.services.kinesis.model.Record;
import software.amazon.awssdk.services.kinesis.model.ShardIteratorType;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.S3Object;

import java.util.List;

import static io.floci.aws.services.scheduler.SchedulerTestHarness.attribute;
import static io.floci.aws.services.scheduler.SchedulerTestHarness.createRole;
import static io.floci.aws.services.scheduler.SchedulerTestHarness.deniedPattern;
import static io.floci.aws.services.scheduler.SchedulerTestHarness.trust;
import static io.floci.aws.services.scheduler.SchedulerTestHarness.uniqueName;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class SchedulerStreamTargetsIntegrationTest extends SchedulerExecutionRoleTestSupport {

    private static KinesisClient kinesis;
    private static FirehoseClient firehose;
    private static S3Client s3;

    @Inject
    FirehoseService firehoseService;

    @BeforeEach
    void openClients() {
        if (kinesis != null) {
            return;
        }
        kinesis = AwsTestClients.create(KinesisClient.builder(), ACCOUNT, Region.US_EAST_1);
        firehose = AwsTestClients.create(FirehoseClient.builder(), ACCOUNT, Region.US_EAST_1);
        s3 = AwsTestClients.create(S3Client.builder().forcePathStyle(true), ACCOUNT, Region.US_EAST_1);
    }

    @AfterAll
    static void closeClients() {
        kinesis.close();
        firehose.close();
        s3.close();
    }

    @Test
    void aRecordReachesTheKinesisStreamUnderItsPartitionKey() {
        String stream = uniqueName("sched-stream");
        kinesis.createStream(r -> r.streamName(stream).shardCount(1));
        cleanup.register(() -> kinesis.deleteStream(r -> r.streamName(stream)));
        String streamArn = "arn:aws:kinesis:us-east-1:" + ACCOUNT + ":stream/" + stream;
        String roleArn = role(uniqueName("sched-stream-role"), statement("Allow", "kinesis:PutRecord", streamArn));
        Target target = new Target(streamArn, roleArn, "plain text", null);
        target.setKinesisParameters(new KinesisParameters("attempt-<aws.scheduler.attempt-number>"));

        harness.fireOnce(target, null);

        String shardId = kinesis.listShards(r -> r.streamName(stream)).shards().getFirst().shardId();
        String iterator = kinesis.getShardIterator(r -> r.streamName(stream).shardId(shardId)
                .shardIteratorType(ShardIteratorType.TRIM_HORIZON)).shardIterator();
        List<Record> records = kinesis.getRecords(r -> r.shardIterator(iterator)).records();
        assertEquals(1, records.size());
        assertEquals("attempt-1", records.getFirst().partitionKey());
        assertEquals("plain text", records.getFirst().data().asUtf8String());
    }

    @Test
    void aRecordReachesTheFirehoseStreamsBucket() {
        String bucket = uniqueName("sched-firehose");
        s3.createBucket(r -> r.bucket(bucket));
        cleanup.register(() -> s3.deleteBucket(r -> r.bucket(bucket)));
        String stream = uniqueName("sched-firehose");
        firehose.createDeliveryStream(r -> r.deliveryStreamName(stream).extendedS3DestinationConfiguration(d -> d
                .roleARN("arn:aws:iam::" + ACCOUNT + ":role/firehose-delivery-role").bucketARN("arn:aws:s3:::" + bucket)));
        cleanup.register(() -> firehose.deleteDeliveryStream(r -> r.deliveryStreamName(stream)));
        String streamArn = "arn:aws:firehose:us-east-1:" + ACCOUNT + ":deliverystream/" + stream;
        String roleArn = role(uniqueName("sched-stream-role"), statement("Allow", "firehose:PutRecord", streamArn));

        harness.fireOnce(streamArn, roleArn, "plain text", null);
        firehoseService.flush(stream);

        List<S3Object> objects = s3.listObjectsV2(r -> r.bucket(bucket)).contents();
        objects.forEach(object -> cleanup.register(() -> s3.deleteObject(r -> r.bucket(bucket).key(object.key()))));
        assertEquals(1, objects.size());
        String key = objects.getFirst().key();
        assertTrue(s3.getObjectAsBytes(r -> r.bucket(bucket).key(key)).asUtf8String().startsWith("plain text"));
    }

    @ParameterizedTest
    @CsvSource({"kinesis,stream/", "firehose,deliverystream/"})
    void aMissingStreamGoesToTheDeadLetterQueueWithoutARetry(String service, String resourcePrefix) {
        String streamArn = "arn:aws:" + service + ":us-east-1:" + ACCOUNT + ":" + resourcePrefix + uniqueName("none");
        String dlqName = uniqueName("sched-stream-dlq");
        String dlqUrl = harness.createQueue(dlqName);
        String roleArn = role(uniqueName("sched-stream-role"),
                SEND_MESSAGE + "," + statement("Allow", service + ":PutRecord", streamArn));

        harness.fireOnce(streamArn, roleArn, "{}", dlqName);

        Message message = harness.deadLetter(dlqUrl);
        assertEquals("ResourceNotFoundException", attribute(message, "ERROR_CODE"));
        assertEquals("0", attribute(message, "RETRY_ATTEMPTS"));
    }

    @ParameterizedTest
    @CsvSource({"kinesis,stream/", "firehose,deliverystream/"})
    void aRoleWithoutPutRecordIsDenied(String service, String resourcePrefix) {
        String streamArn = "arn:aws:" + service + ":us-east-1:" + ACCOUNT + ":" + resourcePrefix + uniqueName("none");
        String dlqName = uniqueName("sched-stream-dlq");
        String dlqUrl = harness.createQueue(dlqName);
        String roleName = uniqueName("sched-stream-role");
        String roleArn = role(roleName, SEND_MESSAGE);

        harness.fireOnce(streamArn, roleArn, "{}", dlqName);

        Message message = harness.deadLetter(dlqUrl);
        assertEquals("AccessDeniedException", attribute(message, "ERROR_CODE"));
        String denied = attribute(message, "ERROR_MESSAGE");
        assertTrue(denied.matches(deniedPattern(roleName, service + ":PutRecord", streamArn)), denied);
    }

    private String role(String name, String statements) {
        return createRole(iam, cleanup, name, trust(SCHEDULER, null), statements);
    }
}
