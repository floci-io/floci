package io.floci.aws.services.pipes;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.dynamodb.backend.DynamoDbStreamReader;
import io.floci.aws.services.kinesis.KinesisService;
import io.floci.aws.services.kinesis.KinesisService.PutRecordResult;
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

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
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
        kinesis = new KinesisService(factory, regionResolver);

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

        kinesis.splitShard(STREAM, FIRST_SHARD, "170141183460469231731687303715884105728", REGION);
        String onLeftChild = put(LOWEST_HASH_KEY, SECOND_SHARD);
        String onRightChild = put(HIGHEST_HASH_KEY, THIRD_SHARD);
        poller.pollKinesis(pipe, REGION);

        assertEquals(List.of(beforeSplit, onLeftChild, onRightChild), deliveredEventIds);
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
