package io.floci.aws.services.pipes;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.dynamodb.backend.DynamoDbStreamReader;
import io.floci.aws.services.kinesis.KinesisService;
import io.floci.aws.services.kinesis.KinesisService.PutRecordResult;
import io.floci.aws.services.kinesis.model.KinesisRecord;
import io.floci.aws.services.pipes.model.Pipe;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.testing.ParallelLocks;
import io.vertx.core.Vertx;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** A Kinesis source pipe reads every shard of its stream, against the real Kinesis service. */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class PipesKinesisShardsTest {

    private static final String REGION = "eu-west-1";
    private static final String ACCOUNT = "111111111111";
    private static final String STREAM = "orders";
    private static final String FIRST_SHARD = "shardId-000000000000";
    private static final String SECOND_SHARD = "shardId-000000000001";
    private static final String THIRD_SHARD = "shardId-000000000002";
    private static final String LOWEST_HASH_KEY = "0";
    private static final String MIDDLE_HASH_KEY = "170141183460469231731687303715884105728";
    private static final String HIGHEST_HASH_KEY = "340282366920938463463374607431768211455";

    private final ObjectMapper mapper = JacksonConfig.jsonMapperBuilder().findAndAddModules().build();
    private final List<String> deliveredEventIds = new ArrayList<>();
    private KinesisService kinesis;
    private PipesPoller poller;

    @BeforeEach
    void setUp() {
        StorageFactory factory = mock(StorageFactory.class);
        Map<String, AccountAwareStorageBackend<?>> stores = new HashMap<>();
        when(factory.create(anyString(), anyString(), any())).thenAnswer(inv -> stores.computeIfAbsent(
                inv.getArgument(1), key -> AccountAwareStorageBackend.inMemory(ACCOUNT)));
        RegionResolver regionResolver = new RegionResolver(REGION, ACCOUNT);
        kinesis = spy(new KinesisService(factory, regionResolver));

        PipesTargetInvoker target = mock(PipesTargetInvoker.class);
        doAnswer(inv -> {
            for (JsonNode record : mapper.readTree(inv.<String>getArgument(1)).get("Records")) {
                deliveredEventIds.add(record.get("eventID").asString());
            }
            return null;
        }).when(target).invoke(any(), anyString(), eq(REGION));
        EmulatorConfig config = mock(EmulatorConfig.class);
        when(config.effectiveBaseUrl()).thenReturn("http://localhost:4566");
        poller = new PipesPoller(mock(Vertx.class), mock(SqsService.class), kinesis, mock(DynamoDbStreamReader.class),
                mock(PipesKafkaConsumerManager.class), target, new PipesFilterMatcher(mapper), mapper, config,
                regionResolver);
    }

    @AfterEach
    void tearDown() {
        poller.shutdown();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void everyShardIsReadOnceAndNamedInItsRecordsEventIds(boolean accountScoped) {
        kinesis.createStream(STREAM, 2, REGION);
        Pipe pipe = pipe(accountScoped);
        String first = put(LOWEST_HASH_KEY, FIRST_SHARD);
        String second = put(HIGHEST_HASH_KEY, SECOND_SHARD);

        poller.pollKinesis(pipe, REGION);
        poller.pollKinesis(pipe, REGION);
        assertEquals(List.of(first, second), deliveredEventIds);

        String laterOnSecond = put(HIGHEST_HASH_KEY, SECOND_SHARD);
        poller.pollKinesis(pipe, REGION);
        assertEquals(List.of(first, second, laterOnSecond), deliveredEventIds);
    }

    @Test
    void recordsWrittenAfterAShardSplitsAreReadFromItsChildren() {
        kinesis.createStream(STREAM, 1, REGION);
        Pipe pipe = pipe(true);
        String beforeSplit = put(LOWEST_HASH_KEY, FIRST_SHARD);
        poller.pollKinesis(pipe, REGION);

        kinesis.splitShard(STREAM, FIRST_SHARD, MIDDLE_HASH_KEY, REGION);
        String onLeftChild = put(LOWEST_HASH_KEY, SECOND_SHARD);
        String onRightChild = put(HIGHEST_HASH_KEY, THIRD_SHARD);
        poller.pollKinesis(pipe, REGION);

        assertEquals(List.of(beforeSplit, onLeftChild, onRightChild), deliveredEventIds);
    }

    @Test
    void aSplitShardIsReadToItsEndBeforeItsChildren() {
        kinesis.createStream(STREAM, 1, REGION);
        Pipe pipe = pipe(true);
        pipe.setSourceParameters(mapper.readTree("{\"KinesisStreamParameters\":{\"BatchSize\":1}}"));
        String first = put(LOWEST_HASH_KEY, FIRST_SHARD);
        String second = put(LOWEST_HASH_KEY, FIRST_SHARD);
        kinesis.splitShard(STREAM, FIRST_SHARD, MIDDLE_HASH_KEY, REGION);
        String onChild = put(LOWEST_HASH_KEY, SECOND_SHARD);

        poller.pollKinesis(pipe, REGION);
        assertEquals(List.of(first), deliveredEventIds);
        poller.pollKinesis(pipe, REGION);
        assertEquals(List.of(first, second, onChild), deliveredEventIds);
    }

    @Test
    void aMergedShardWaitsForBothItsParents() {
        kinesis.createStream(STREAM, 2, REGION);
        Pipe pipe = pipe(true);
        pipe.setSourceParameters(mapper.readTree("{\"KinesisStreamParameters\":{\"BatchSize\":1}}"));
        String onFirst = put(LOWEST_HASH_KEY, FIRST_SHARD);
        String onSecond = put(HIGHEST_HASH_KEY, SECOND_SHARD);
        String laterOnSecond = put(HIGHEST_HASH_KEY, SECOND_SHARD);
        kinesis.mergeShards(STREAM, FIRST_SHARD, SECOND_SHARD, REGION);
        String onMerged = put(HIGHEST_HASH_KEY, THIRD_SHARD);

        poller.pollKinesis(pipe, REGION);
        assertEquals(List.of(onFirst, onSecond), deliveredEventIds);
        poller.pollKinesis(pipe, REGION);
        assertEquals(List.of(onFirst, onSecond, laterOnSecond, onMerged), deliveredEventIds);
    }

    @Test
    void aClosedShardReadToItsEndIsNotReadAgain() {
        kinesis.createStream(STREAM, 1, REGION);
        Pipe pipe = pipe(true);
        put(LOWEST_HASH_KEY, FIRST_SHARD);
        kinesis.splitShard(STREAM, FIRST_SHARD, MIDDLE_HASH_KEY, REGION);
        poller.pollKinesis(pipe, REGION);
        clearInvocations(kinesis);

        poller.pollKinesis(pipe, REGION);

        // Only the two open children.
        verify(kinesis, times(2)).getRecordsForAccount(anyString(), anyString(), any(), anyString());
    }

    @Test
    void aStreamRecreatedUnderTheSameNameIsReadFromItsFirstShard() {
        kinesis.createStream(STREAM, 1, REGION);
        Pipe pipe = pipe(true);
        kinesis.splitShard(STREAM, FIRST_SHARD, MIDDLE_HASH_KEY, REGION);
        poller.pollKinesis(pipe, REGION);
        kinesis.deleteStream(STREAM, REGION);
        kinesis.createStream(STREAM, 1, REGION);
        String onNewStream = put(LOWEST_HASH_KEY, FIRST_SHARD);

        poller.pollKinesis(pipe, REGION);

        assertEquals(List.of(onNewStream), deliveredEventIds);
    }

    @Test
    void aStreamRecreatedAndSplitBetweenPollsIsReadFromItsFirstShard() {
        kinesis.createStream(STREAM, 1, REGION);
        Pipe pipe = pipe(true);
        kinesis.splitShard(STREAM, FIRST_SHARD, MIDDLE_HASH_KEY, REGION);
        poller.pollKinesis(pipe, REGION);
        kinesis.deleteStream(STREAM, REGION);
        kinesis.createStream(STREAM, 1, REGION);
        String onNewStream = put(LOWEST_HASH_KEY, FIRST_SHARD);
        kinesis.splitShard(STREAM, FIRST_SHARD, MIDDLE_HASH_KEY, REGION);
        String onNewChild = put(LOWEST_HASH_KEY, SECOND_SHARD);

        poller.pollKinesis(pipe, REGION);

        assertEquals(List.of(onNewStream, onNewChild), deliveredEventIds);
    }

    @Test
    void aShardThatCannotBeReadDoesNotHoldBackTheOthers() {
        kinesis.createStream(STREAM, 2, REGION);
        Pipe pipe = pipe(true);
        put(LOWEST_HASH_KEY, FIRST_SHARD);
        String onSecond = put(HIGHEST_HASH_KEY, SECOND_SHARD);
        String unreadable = kinesis.getShardIteratorForAccount(ACCOUNT, STREAM, FIRST_SHARD, "TRIM_HORIZON", null, REGION);
        doThrow(new AwsException("InternalFailure", "unreadable", 500)).when(kinesis)
                .getRecordsForAccount(anyString(), eq(unreadable), any(), anyString());

        poller.pollKinesis(pipe, REGION);

        assertEquals(List.of(onSecond), deliveredEventIds);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aLatestPipeDeliversOnlyRecordsWrittenAfterItsFirstPoll(boolean accountScoped) {
        kinesis.createStream(STREAM, 2, REGION);
        Pipe pipe = startingAt(pipe(accountScoped), "{\"StartingPosition\":\"LATEST\"}");
        put(LOWEST_HASH_KEY, FIRST_SHARD);
        put(HIGHEST_HASH_KEY, SECOND_SHARD);

        poller.pollKinesis(pipe, REGION);
        assertEquals(List.of(), deliveredEventIds);

        String laterOnFirst = put(LOWEST_HASH_KEY, FIRST_SHARD);
        String laterOnSecond = put(HIGHEST_HASH_KEY, SECOND_SHARD);
        poller.pollKinesis(pipe, REGION);
        assertEquals(List.of(laterOnFirst, laterOnSecond), deliveredEventIds);
    }

    @Test
    void aLatestPipePinsAShardBeforeItsParentIsReadToItsEnd() {
        kinesis.createStream(STREAM, 1, REGION);
        Pipe pipe = startingAt(pipe(true), "{\"StartingPosition\":\"LATEST\"}");
        put(LOWEST_HASH_KEY, FIRST_SHARD);
        kinesis.splitShard(STREAM, FIRST_SHARD, MIDDLE_HASH_KEY, REGION);
        put(LOWEST_HASH_KEY, SECOND_SHARD);
        String parent = kinesis.getShardIteratorForAccount(ACCOUNT, STREAM, FIRST_SHARD, "LATEST", null, REGION);
        doThrow(new AwsException("InternalFailure", "unreadable", 500)).doCallRealMethod().when(kinesis)
                .getRecordsForAccount(anyString(), eq(parent), any(), anyString());

        poller.pollKinesis(pipe, REGION);
        String afterTheFirstPoll = put(LOWEST_HASH_KEY, SECOND_SHARD);
        poller.pollKinesis(pipe, REGION);

        assertEquals(List.of(afterTheFirstPoll), deliveredEventIds);
    }

    @Test
    void aShardCreatedAfterALatestPipeStartedIsReadFromItsFirstRecord() {
        kinesis.createStream(STREAM, 1, REGION);
        Pipe pipe = startingAt(pipe(true), "{\"StartingPosition\":\"LATEST\"}");
        put(LOWEST_HASH_KEY, FIRST_SHARD);
        poller.pollKinesis(pipe, REGION);

        kinesis.splitShard(STREAM, FIRST_SHARD, MIDDLE_HASH_KEY, REGION);
        String onLeftChild = put(LOWEST_HASH_KEY, SECOND_SHARD);
        String onRightChild = put(HIGHEST_HASH_KEY, THIRD_SHARD);
        poller.pollKinesis(pipe, REGION);

        assertEquals(List.of(onLeftChild, onRightChild), deliveredEventIds);
    }

    @Test
    void aLatestPipeReadsAStreamRecreatedUnderTheSameNameFromItsFirstRecord() {
        kinesis.createStream(STREAM, 1, REGION);
        Pipe pipe = startingAt(pipe(true), "{\"StartingPosition\":\"LATEST\"}");
        poller.pollKinesis(pipe, REGION);
        kinesis.deleteStream(STREAM, REGION);
        kinesis.createStream(STREAM, 1, REGION);
        String onNewStream = put(LOWEST_HASH_KEY, FIRST_SHARD);

        poller.pollKinesis(pipe, REGION);

        assertEquals(List.of(onNewStream), deliveredEventIds);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void anAtTimestampPipeDeliversRecordsFromItsTimestampOn(boolean accountScoped) {
        kinesis.createStream(STREAM, 1, REGION);
        // Recent, so the stream still retains the records around it.
        Instant start = Instant.ofEpochSecond(Instant.now().getEpochSecond() - 60);
        Pipe pipe = startingAt(pipe(accountScoped), "{\"StartingPosition\":\"AT_TIMESTAMP\","
                + "\"StartingPositionTimestamp\":" + start.getEpochSecond() + "}");
        put(LOWEST_HASH_KEY, FIRST_SHARD);
        String atTheTimestamp = put(LOWEST_HASH_KEY, FIRST_SHARD);
        String afterIt = put(LOWEST_HASH_KEY, FIRST_SHARD);
        List<KinesisRecord> records = kinesis.describeStreamForAccount(ACCOUNT, STREAM, REGION)
                .getShards().get(0).getRecords();
        records.get(0).setApproximateArrivalTimestamp(start.minusSeconds(1));
        records.get(1).setApproximateArrivalTimestamp(start);
        records.get(2).setApproximateArrivalTimestamp(start.plusSeconds(1));

        poller.pollKinesis(pipe, REGION);

        assertEquals(List.of(atTheTimestamp, afterIt), deliveredEventIds);
    }

    @Test
    void anAtTimestampPipeWithATimestampAheadDeliversNothingWrittenBeforeIt() {
        kinesis.createStream(STREAM, 1, REGION);
        Pipe pipe = startingAt(pipe(true), "{\"StartingPosition\":\"AT_TIMESTAMP\","
                + "\"StartingPositionTimestamp\":" + (Instant.now().getEpochSecond() + 3600) + "}");
        put(LOWEST_HASH_KEY, FIRST_SHARD);
        poller.pollKinesis(pipe, REGION);
        // Written after the pipe's first poll, and still before its timestamp.
        put(LOWEST_HASH_KEY, FIRST_SHARD);

        poller.pollKinesis(pipe, REGION);

        assertEquals(List.of(), deliveredEventIds);
    }

    private Pipe startingAt(Pipe pipe, String kinesisStreamParameters) {
        pipe.setSourceParameters(mapper.readTree("{\"KinesisStreamParameters\":" + kinesisStreamParameters + "}"));
        return pipe;
    }

    /** Writes one record by explicit hash key and returns the event ID AWS gives it. */
    private String put(String explicitHashKey, String expectedShardId) {
        PutRecordResult result = kinesis.putRecordWithShardId(STREAM, new byte[]{1}, "pk", explicitHashKey, REGION);
        assertEquals(expectedShardId, result.shardId());
        return result.shardId() + ":" + result.sequenceNumber();
    }

    private static Pipe pipe(boolean accountScoped) {
        Pipe pipe = new Pipe();
        pipe.setName("shards");
        pipe.setArn("arn:aws:pipes:" + REGION + ":" + ACCOUNT + ":pipe/shards");
        pipe.setSource("arn:aws:kinesis:" + REGION + ":" + ACCOUNT + ":stream/" + STREAM);
        pipe.setTarget("arn:aws:lambda:" + REGION + ":" + ACCOUNT + ":function:target");
        pipe.setAccountId(accountScoped ? ACCOUNT : null);
        return pipe;
    }
}
