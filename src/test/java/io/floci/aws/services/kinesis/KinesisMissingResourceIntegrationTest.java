package io.floci.aws.services.kinesis;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kinesis.KinesisClient;
import software.amazon.awssdk.services.kinesis.model.EncryptionType;
import software.amazon.awssdk.services.kinesis.model.MetricsName;
import software.amazon.awssdk.services.kinesis.model.ScalingType;
import software.amazon.awssdk.services.kinesis.model.ShardIteratorType;
import software.amazon.awssdk.services.kinesis.model.StreamMode;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** What each operation answers for a stream, a shard or a consumer that does not exist, as measured on AWS. */
@QuarkusTest
class KinesisMissingResourceIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String ARN = "arn:aws:kinesis:eu-central-2:" + ACCOUNT + ":stream/";
    private static final String GONE = "gone";
    private static final String GONE_ARN = ARN + GONE;
    private static final String SHARD = KinesisTestStreams.shardId(0);
    private static final String NO_SHARD = KinesisTestStreams.shardId(99);
    private static final String POLICY = "{\"Version\":\"2012-10-17\",\"Statement\":[]}";
    private static final String TOO_FEW = "Both streamARN and consumer name must be provided if consumerARN is not "
            + "provided.";
    private static final String MISMATCH = "Input parameter mismatch. Provide either the ConsumerARN alone or StreamARN "
            + "with ConsumerName.";

    private KinesisClient kinesis;
    private KinesisTestStreams streams;

    @BeforeEach
    void openClient() {
        kinesis = AwsTestClients.create(KinesisClient.builder(), "test", Region.EU_CENTRAL_2);
        streams = new KinesisTestStreams(kinesis);
    }

    @AfterEach
    void closeClient() {
        try {
            streams.close();
        } finally {
            kinesis.close();
        }
    }

    /** A call on a missing resource, named by its operation. */
    private record Call(String operation, Consumer<KinesisClient> send) {
        @Override
        public String toString() {
            return operation;
        }
    }

    static List<Call> callsOnAMissingStream() {
        SdkBytes data = SdkBytes.fromUtf8String("x");
        return List.of(
                new Call("AddTagsToStream", k -> k.addTagsToStream(r -> r.streamName(GONE).tags(Map.of("a", "b")))),
                new Call("DecreaseStreamRetentionPeriod", k -> k.decreaseStreamRetentionPeriod(
                        r -> r.streamName(GONE).retentionPeriodHours(24))),
                new Call("DeleteResourcePolicy", k -> k.deleteResourcePolicy(r -> r.resourceARN(GONE_ARN))),
                new Call("DeleteStream", k -> k.deleteStream(r -> r.streamName(GONE))),
                new Call("DeregisterStreamConsumer", k -> k.deregisterStreamConsumer(
                        r -> r.streamARN(GONE_ARN).consumerName("c"))),
                new Call("DescribeStream", k -> k.describeStream(r -> r.streamName(GONE))),
                new Call("DescribeStream by ARN", k -> k.describeStream(r -> r.streamARN(GONE_ARN))),
                new Call("DescribeStreamConsumer", k -> k.describeStreamConsumer(
                        r -> r.streamARN(GONE_ARN).consumerName("c"))),
                new Call("DescribeStreamConsumer by ARN", k -> k.describeStreamConsumer(
                        r -> r.consumerARN(GONE_ARN + "/consumer/c:1"))),
                new Call("DescribeStreamSummary", k -> k.describeStreamSummary(r -> r.streamName(GONE))),
                new Call("EnableEnhancedMonitoring", k -> k.enableEnhancedMonitoring(
                        r -> r.streamName(GONE).shardLevelMetrics(MetricsName.INCOMING_BYTES))),
                new Call("GetResourcePolicy", k -> k.getResourcePolicy(r -> r.resourceARN(GONE_ARN))),
                new Call("ListShards", k -> k.listShards(r -> r.streamName(GONE))),
                new Call("ListStreamConsumers", k -> k.listStreamConsumers(r -> r.streamARN(GONE_ARN))),
                new Call("ListTagsForResource", k -> k.listTagsForResource(r -> r.resourceARN(GONE_ARN))),
                new Call("ListTagsForStream", k -> k.listTagsForStream(r -> r.streamName(GONE))),
                new Call("MergeShards", k -> k.mergeShards(
                        r -> r.streamName(GONE).shardToMerge(SHARD).adjacentShardToMerge(NO_SHARD))),
                new Call("PutRecord", k -> k.putRecord(r -> r.streamName(GONE).data(data).partitionKey("k"))),
                new Call("PutRecords", k -> k.putRecords(
                        r -> r.streamName(GONE).records(record -> record.data(data).partitionKey("k")))),
                new Call("RegisterStreamConsumer", k -> k.registerStreamConsumer(
                        r -> r.streamARN(GONE_ARN).consumerName("c"))),
                new Call("SplitShard", k -> k.splitShard(
                        r -> r.streamName(GONE).shardToSplit(SHARD).newStartingHashKey("10"))),
                new Call("StartStreamEncryption", k -> k.startStreamEncryption(
                        r -> r.streamName(GONE).encryptionType(EncryptionType.KMS).keyId("alias/aws/kinesis"))),
                new Call("TagResource", k -> k.tagResource(r -> r.resourceARN(GONE_ARN).tags(Map.of("a", "b")))),
                new Call("UpdateShardCount", k -> k.updateShardCount(
                        r -> r.streamName(GONE).targetShardCount(1).scalingType(ScalingType.UNIFORM_SCALING))),
                new Call("UpdateStreamMode", k -> k.updateStreamMode(
                        r -> r.streamARN(GONE_ARN).streamModeDetails(mode -> mode.streamMode(StreamMode.PROVISIONED)))));
    }

    @ParameterizedTest
    @MethodSource("callsOnAMissingStream")
    void aMissingStreamIsNamedWithItsAccount(Call call) {
        assertNotFound("Stream gone under account " + ACCOUNT + " not found.", call.send());
    }

    @Test
    void anIteratorNamesTheShardWhetherOrNotItsStreamExists() {
        String stream = streams.create("missing-shard", 1);
        for (String name : List.of(stream, GONE)) {
            assertNotFound("Shard " + NO_SHARD + " in stream " + name + " under account " + ACCOUNT
                    + " does not exist", iteratorOf(name, NO_SHARD));
            assertNotFound("Shard shardId-002147483647 in stream " + name + " under account " + ACCOUNT
                    + " does not exist", iteratorOf(name, "2147483647"));
            for (String shardId : List.of("nope", "2147483648", "shardId-999999999999")) {
                assertNotFound("Could not find shard " + shardId + " in stream " + name + " under account " + ACCOUNT
                        + ".", iteratorOf(name, shardId));
            }
        }
    }

    @Test
    void aShardIsFoundByItsNumberAlone() {
        String stream = streams.create("short-shard", 1);
        kinesis.putRecord(r -> r.streamName(stream).data(SdkBytes.fromUtf8String("x")).partitionKey("k"));

        for (String shardId : List.of("0", "shardId-0", "x-0", "shardId-0000000000000")) {
            String iterator = kinesis.getShardIterator(r -> r.streamName(stream).shardId(shardId)
                    .shardIteratorType(ShardIteratorType.TRIM_HORIZON)).shardIterator();
            assertEquals(1, kinesis.getRecords(r -> r.shardIterator(iterator)).records().size(), shardId);
        }
        assertNotFound("Could not find shard a-b-0 in stream " + stream + " under account " + ACCOUNT + ".",
                iteratorOf(stream, "a-b-0"));
        assertNotFound("Shard " + NO_SHARD + " in stream " + stream + " under account " + ACCOUNT + " does not exist",
                iteratorOf(stream, "99"));
        assertNotFound("Could not find shard " + NO_SHARD + " in stream " + stream + " under account " + ACCOUNT + ".",
                k -> k.splitShard(r -> r.streamName(stream).shardToSplit("99").newStartingHashKey("10")));
    }

    @Test
    void splitAndMergeNameTheMissingShard() {
        String stream = streams.create("missing-shard", 1);
        String message = "Could not find shard " + NO_SHARD + " in stream " + stream + " under account " + ACCOUNT + ".";

        assertNotFound(message, k -> k.splitShard(
                r -> r.streamName(stream).shardToSplit(NO_SHARD).newStartingHashKey("10")));
        assertNotFound(message, k -> k.mergeShards(
                r -> r.streamName(stream).shardToMerge(NO_SHARD).adjacentShardToMerge(SHARD)));
        assertNotFound(message, k -> k.mergeShards(
                r -> r.streamName(stream).shardToMerge(SHARD).adjacentShardToMerge(NO_SHARD)));
    }

    @Test
    void aMissingConsumerIsNamedWithItsStream() {
        String stream = streams.create("missing-consumer", 1);
        String consumer = ARN + stream + "/consumer/none:1";
        String byName = "Consumer none under stream: " + stream + ", account " + ACCOUNT + " not found.";
        String byArn = "Consumer none with creation timestamp 1 under stream: " + stream + ", account " + ACCOUNT
                + " not found.";
        String byPolicy = "Consumer none with creation timestamp 1 under stream " + stream + " and account " + ACCOUNT
                + " not found.";

        assertNotFound(byName, k -> k.describeStreamConsumer(r -> r.streamARN(ARN + stream).consumerName("none")));
        assertNotFound(byName, k -> k.deregisterStreamConsumer(r -> r.streamARN(ARN + stream).consumerName("none")));
        assertNotFound(byName, k -> k.listTagsForResource(r -> r.resourceARN(consumer)));
        assertNotFound(byName, k -> k.tagResource(r -> r.resourceARN(consumer).tags(Map.of("a", "b"))));
        assertNotFound(byName, k -> k.untagResource(r -> r.resourceARN(consumer).tagKeys("a")));
        assertNotFound(byArn, k -> k.describeStreamConsumer(r -> r.consumerARN(consumer)));
        assertNotFound(byArn, k -> k.deregisterStreamConsumer(r -> r.consumerARN(consumer)));
        assertNotFound(byPolicy, k -> k.getResourcePolicy(r -> r.resourceARN(consumer)));
        assertNotFound(byPolicy, k -> k.putResourcePolicy(r -> r.resourceARN(consumer).policy(POLICY)));
        assertNotFound(byPolicy, k -> k.deleteResourcePolicy(r -> r.resourceARN(consumer)));
    }

    @Test
    void aDeregisteredConsumerIsGone() {
        String stream = "deregister-" + UUID.randomUUID();
        kinesis.createStream(r -> r.streamName(stream).shardCount(1));
        try {
            String consumer = kinesis.registerStreamConsumer(r -> r.streamARN(ARN + stream).consumerName("c"))
                    .consumer().consumerARN();
            kinesis.deregisterStreamConsumer(
                    r -> r.streamARN(ARN + stream).consumerName("c").consumerARN(consumer));

            assertEquals(List.of(), kinesis.listStreamConsumers(r -> r.streamARN(ARN + stream)).consumers());
            assertNotFound("Consumer c under stream: " + stream + ", account " + ACCOUNT + " not found.",
                    k -> k.deregisterStreamConsumer(r -> r.streamARN(ARN + stream).consumerName("c")));
        } finally {
            kinesis.deleteStream(r -> r.streamName(stream).enforceConsumerDeletion(true));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aConsumerIsNamedByItsArnOrByItsStreamAndName(boolean describe) {
        assertRefused(TOO_FEW, describe, null, null, null);
        assertRefused(TOO_FEW, describe, GONE_ARN, null, null);
        assertRefused(TOO_FEW, describe, null, "c", null);
        assertRefused(MISMATCH, describe, ARN + "other", null, GONE_ARN + "/consumer/c:1");
        assertRefused(MISMATCH, describe, null, "d", GONE_ARN + "/consumer/c:1");
    }

    @Test
    void aBadlyFormedConsumerArnIsRefused() {
        String noTimestamp = GONE_ARN + "/consumer/c";
        String timestamp = GONE_ARN + "/consumer/c:99999999999999999999";

        assertInvalid("The input ARN \"" + noTimestamp + "\" is invalid",
                k -> k.listTagsForResource(r -> r.resourceARN(noTimestamp)));
        assertInvalid("The input ARN \"" + noTimestamp + "\" is invalid",
                k -> k.getResourcePolicy(r -> r.resourceARN(noTimestamp)));
        assertInvalid("The creation timestamp \"99999999999999999999\" in the ARN \"" + timestamp + "\" is invalid",
                k -> k.describeStreamConsumer(r -> r.consumerARN(timestamp)));
    }

    private void assertInvalid(String message, Consumer<KinesisClient> call) {
        assertEquals(message, assertAwsError("InvalidArgumentException", 400, () -> call.accept(kinesis))
                .awsErrorDetails().errorMessage());
    }

    private void assertRefused(String message, boolean describe, String streamArn, String name, String consumerArn) {
        assertInvalid(message, describe
                ? k -> k.describeStreamConsumer(
                        r -> r.streamARN(streamArn).consumerName(name).consumerARN(consumerArn))
                : k -> k.deregisterStreamConsumer(
                        r -> r.streamARN(streamArn).consumerName(name).consumerARN(consumerArn)));
    }

    private static Consumer<KinesisClient> iteratorOf(String stream, String shardId) {
        return k -> k.getShardIterator(
                r -> r.streamName(stream).shardId(shardId).shardIteratorType(ShardIteratorType.LATEST));
    }

    private void assertNotFound(String message, Consumer<KinesisClient> call) {
        assertEquals(message, assertAwsError("ResourceNotFoundException", 400, () -> call.accept(kinesis))
                .awsErrorDetails().errorMessage());
    }
}
