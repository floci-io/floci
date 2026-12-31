package io.floci.aws.services.firehose;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.firehose.model.DeliveryStreamDescription;
import io.floci.aws.services.firehose.model.DeliveryStreamDescription.S3Destination;
import io.floci.aws.services.firehose.model.Record;
import io.floci.aws.services.firehose.model.RedshiftDestination;
import io.floci.aws.services.kinesis.KinesisService;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.PutObjectOptions;
import io.floci.aws.testing.MutableClock;
import io.floci.aws.testing.ThreadStates;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.UnaryOperator;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

import static io.floci.aws.testing.TestPatterns.UUID_PATTERN;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class FirehoseServiceTest {

    /** AWS delivers every format as application/octet-stream, compressed or not. */
    private static final String OCTET_STREAM = "application/octet-stream";
    private static final String FIVE_RECORDS = "{\"n\":0}\n{\"n\":1}\n{\"n\":2}\n{\"n\":3}\n{\"n\":4}\n";

    private FirehoseService firehoseService;
    private KinesisService kinesisService;
    private boolean appendRecordNewline = true;
    private FirehoseLambdaTransformer lambdaTransformer;
    private StorageFactory storageFactory;
    private Map<String, AccountAwareStorageBackend<?>> backends;
    private S3Service s3Service;
    private MutableClock clock;

    @BeforeEach
    void setUp() {
        storageFactory = Mockito.mock(StorageFactory.class);
        // A backend per store, keyed by file name, exactly as the real StorageFactory
        // reuses backends by path. One shared instance would put KinesisStream values in
        // the map FirehoseService.scan() reads as delivery streams; a fresh instance per
        // create() call would make a second service over "the same storage" impossible
        // to build, which is what the restart test needs.
        backends = new HashMap<>();
        when(storageFactory.create(anyString(), anyString(), any()))
                .thenAnswer(invocation -> backends.computeIfAbsent(
                        invocation.getArgument(0) + "/" + invocation.getArgument(1),
                        k -> AccountAwareStorageBackend.inMemory("000000000000")));
        s3Service = Mockito.mock(S3Service.class);
        clock = new MutableClock();
        firehoseService = newService(0);
    }

    private FirehoseService newService(int flushRecordCount) {
        return newService(flushRecordCount, UnaryOperator.identity());
    }

    @Test
    void listDeliveryStreamsSortsAndPaginatesAfterExclusiveCursor() {
        firehoseService.createDeliveryStream("z-stream", null);
        firehoseService.createDeliveryStream("a-stream", null);
        firehoseService.createDeliveryStream("m-stream", null);

        assertEquals(new FirehoseService.DeliveryStreamPage(List.of("a-stream"), true),
                firehoseService.listDeliveryStreams(1, null, null));
        assertEquals(new FirehoseService.DeliveryStreamPage(List.of("m-stream"), true),
                firehoseService.listDeliveryStreams(1, "a-stream", null));
        assertEquals(new FirehoseService.DeliveryStreamPage(List.of("m-stream", "z-stream"), false),
                firehoseService.listDeliveryStreams(10, "b-stream", null));
        assertEquals(new FirehoseService.DeliveryStreamPage(List.of(), false),
                firehoseService.listDeliveryStreams(1, "z-stream", null));
    }

    /**
     * @param kinesisDecorator applied to the source service before the poller sees it,
     *                         e.g. {@code Mockito::spy} to park a poll mid-way.
     */
    private FirehoseService newService(int flushRecordCount, UnaryOperator<KinesisService> kinesisDecorator) {
        EmulatorConfig.FirehoseServiceConfig firehoseCfg = mock(EmulatorConfig.FirehoseServiceConfig.class);
        when(firehoseCfg.enabled()).thenReturn(true);
        when(firehoseCfg.tickIntervalSeconds()).thenReturn(10L);
        when(firehoseCfg.flushRecordCount()).thenReturn(flushRecordCount);
        when(firehoseCfg.appendRecordNewline()).thenReturn(appendRecordNewline);
        EmulatorConfig.ServicesConfig servicesCfg = mock(EmulatorConfig.ServicesConfig.class);
        when(servicesCfg.firehose()).thenReturn(firehoseCfg);
        EmulatorConfig config = mock(EmulatorConfig.class);
        when(config.services()).thenReturn(servicesCfg);

        RegionResolver regionResolver = new RegionResolver("us-east-1", "000000000000");
        // A real KinesisService, not a mock: the point of the source poller is that it
        // sees what a GetRecords consumer sees, and a stubbed one could not show that.
        kinesisService = kinesisDecorator.apply(new KinesisService(storageFactory, regionResolver));
        lambdaTransformer = mock(FirehoseLambdaTransformer.class);
        return new FirehoseService(storageFactory, s3Service, kinesisService,
                regionResolver, clock, config, mock(FirehoseParquetConverter.class), lambdaTransformer);
    }

    /** The committed source checkpoint, as a restarted service would read it back. */
    @SuppressWarnings("unchecked")
    private Optional<Map<String, String>> durableCheckpoint(String deliveryStream) {
        AccountAwareStorageBackend<Map<String, String>> store =
                (AccountAwareStorageBackend<Map<String, String>>) backends.get("firehose/source-iterators.json");
        return store.getForAccount("000000000000", "us-east-1/" + deliveryStream);
    }

    private static S3Destination destination(String bucketArn, String compressionFormat) {
        S3Destination s3 = new S3Destination();
        s3.setBucketArn(bucketArn);
        s3.setCompressionFormat(compressionFormat);
        return s3;
    }

    private void putRecords(String streamName, int count) {
        for (int i = 0; i < count; i++) {
            firehoseService.putRecord(streamName, new Record(("{\"n\":" + i + "}").getBytes(StandardCharsets.UTF_8)));
        }
    }

    /** Puts a few small records and forces delivery, the way the interval trigger eventually would. */
    private void putRecordsAndFlush(String streamName) {
        putRecords(streamName, 5);
        firehoseService.flush(streamName);
    }

    private record Delivered(String key, byte[] body, String contentType, String contentEncoding) {
        String text() {
            return new String(body, StandardCharsets.UTF_8);
        }

        String decoded(FirehoseCompression format) throws IOException {
            return new String(FirehoseCompressionDecoder.decompress(format, body), StandardCharsets.UTF_8);
        }
    }

    private Delivered delivered(String expectedBucket) {
        return delivered(expectedBucket, 1);
    }

    /** The most recent of exactly {@code attempts} S3 writes. */
    private Delivered delivered(String expectedBucket, int attempts) {
        ArgumentCaptor<String> bucket = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> key = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<byte[]> body = ArgumentCaptor.forClass(byte[].class);
        ArgumentCaptor<String> contentType = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<PutObjectOptions> options = ArgumentCaptor.forClass(PutObjectOptions.class);
        verify(s3Service, times(attempts)).putObject(bucket.capture(), key.capture(), body.capture(),
                contentType.capture(), anyMap(), options.capture());
        assertEquals(expectedBucket, bucket.getValue());
        return new Delivered(key.getValue(), body.getValue(), contentType.getValue(),
                options.getValue().getContentEncoding());
    }

    private String deliveredKey(String expectedBucket) {
        return delivered(expectedBucket).key();
    }

    private void verifyNothingDelivered() {
        verify(s3Service, never()).putObject(anyString(), anyString(), any(byte[].class), anyString(),
                anyMap(), any(PutObjectOptions.class));
    }

    @Test
    void migratesLegacyAccountAndNameKeysOnlyForMatchingOwner() {
        DeliveryStreamDescription legacy = new DeliveryStreamDescription(
                "legacy", "arn:aws:firehose:us-east-1:111111111111:deliverystream/legacy", null, null);
        legacy.setAccountId("111111111111");
        AccountAwareStorageBackend<DeliveryStreamDescription> streams =
                (AccountAwareStorageBackend<DeliveryStreamDescription>) backends.get("firehose/streams.json");
        streams.putForAccount("111111111111", "legacy", legacy);

        assertEquals("legacy", firehoseService.describeDeliveryStream("111111111111", "us-east-1", "legacy")
                .getDeliveryStreamName());
        assertFalse(streams.getForAccount("111111111111", "legacy").isPresent());
        assertTrue(streams.getForAccount("111111111111", "us-east-1/legacy").isPresent());

        DeliveryStreamDescription wrongRegion = new DeliveryStreamDescription(
                "wrong-region", "arn:aws:firehose:eu-west-1:111111111111:deliverystream/wrong-region", null, null);
        wrongRegion.setAccountId("111111111111");
        streams.putForAccount("111111111111", "wrong-region", wrongRegion);
        assertThrows(AwsException.class,
                () -> firehoseService.describeDeliveryStream("111111111111", "us-east-1", "wrong-region"),
                "legacy entries from another region must not be adopted");
    }

    /**
     * IAM's tag lookup reads the tags of the delivery stream whose ARN it is given, as tag calls leave them, and those
     * of one stored under the account's key from before the key named the Region, in place, without migrating it;
     * nothing for an ARN of another account or Region, or of no stream.
     */
    @Test
    @SuppressWarnings("unchecked")
    void storedTagsAreTheTagsOfTheDeliveryStreamTheArnNames() {
        String arn = firehoseService.createDeliveryStream("tagged", null);
        firehoseService.tagDeliveryStream("tagged", List.of(new DeliveryStreamDescription.Tag("team", "data"),
                new DeliveryStreamDescription.Tag("env", "test")));
        firehoseService.untagDeliveryStream("tagged", List.of("env"));
        String legacyArn = "arn:aws:firehose:us-east-1:000000000000:deliverystream/legacy";
        DeliveryStreamDescription legacy = new DeliveryStreamDescription("legacy", legacyArn, null, null);
        legacy.setAccountId("000000000000");
        legacy.setTags(List.of(new DeliveryStreamDescription.Tag("tier", "web")));
        AccountAwareStorageBackend<DeliveryStreamDescription> streams =
                (AccountAwareStorageBackend<DeliveryStreamDescription>) backends.get("firehose/streams.json");
        streams.putForAccount("000000000000", "legacy", legacy);

        assertEquals(Map.of("team", "data"), firehoseService.storedTags(arn));
        assertEquals(Map.of("tier", "web"), firehoseService.storedTags(legacyArn));
        assertTrue(streams.getForAccount("000000000000", "legacy").isPresent());
        assertEquals(Map.of(), firehoseService.storedTags(arn.replace(":000000000000:", ":111122223333:")));
        assertEquals(Map.of(), firehoseService.storedTags(arn.replace(":us-east-1:", ":eu-west-1:")));
        assertEquals(Map.of(), firehoseService.storedTags(arn + "0"));
        assertEquals(Map.of(), firehoseService.storedTags("arn:aws:s3:::tagged"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void aPersistedRedshiftBackupGetsTheDefaultsOnDescribe() {
        S3Destination intermediate = new S3Destination();
        intermediate.setBucketArn("arn:aws:s3:::stage");
        S3Destination backup = new S3Destination();
        backup.setBucketArn("arn:aws:s3:::bk");
        RedshiftDestination redshift = new RedshiftDestination();
        redshift.setS3BackupMode("Enabled");
        redshift.setS3(intermediate);
        redshift.setS3Backup(backup);
        // Built the way Jackson reads a stored stream: the no-arg constructor fills no defaults.
        DeliveryStreamDescription persisted = new DeliveryStreamDescription();
        persisted.setDeliveryStreamName("persisted");
        persisted.setDeliveryStreamARN("arn:aws:firehose:us-east-1:000000000000:deliverystream/persisted");
        persisted.setAccountId("000000000000");
        persisted.setDestinations(List.of(new DeliveryStreamDescription.Destination(redshift)));
        AccountAwareStorageBackend<DeliveryStreamDescription> streams =
                (AccountAwareStorageBackend<DeliveryStreamDescription>) backends.get("firehose/streams.json");
        streams.putForAccount("000000000000", "us-east-1/persisted", persisted);

        S3Destination described = firehoseService.describeDeliveryStream("persisted").getDestinations().get(0)
                .getRedshiftDestinationDescription().getS3Backup();

        assertEquals(false, described.getCloudWatchLoggingOptions().getEnabled());
        assertEquals("UNCOMPRESSED", described.getCompressionFormat());
    }

    @Test
    void isolatesSameStreamNameAcrossAccountsAndRegionsIncludingFlushAndDelete() {
        String firstArn = firehoseService.createDeliveryStream("us-east-1", "111111111111", "shared", null,
                List.of(), null, null);
        String secondArn = firehoseService.createDeliveryStream("eu-west-1", "222222222222", "shared", null,
                List.of(), null, null);

        assertTrue(firstArn.contains(":us-east-1:111111111111:deliverystream/shared"));
        assertTrue(secondArn.contains(":eu-west-1:222222222222:deliverystream/shared"));

        firehoseService.putRecord("111111111111", "us-east-1", "shared",
                new Record("first".getBytes(StandardCharsets.UTF_8)));
        firehoseService.putRecord("222222222222", "eu-west-1", "shared",
                new Record("second".getBytes(StandardCharsets.UTF_8)));
        firehoseService.flush("111111111111", "us-east-1", "shared");

        verify(s3Service).putObject(eq("floci-firehose-results"), anyString(),
                argThat(body -> new String(body, StandardCharsets.UTF_8).equals("first\n")),
                eq(OCTET_STREAM), anyMap(), any(PutObjectOptions.class));
        verify(s3Service, times(1)).putObject(anyString(), anyString(), any(byte[].class), anyString(),
                anyMap(), any(PutObjectOptions.class));
        assertEquals("shared", firehoseService.describeDeliveryStream("222222222222", "eu-west-1", "shared")
                .getDeliveryStreamName());

        firehoseService.deleteDeliveryStream("111111111111", "us-east-1", "shared");
        assertEquals("shared", firehoseService.describeDeliveryStream("222222222222", "eu-west-1", "shared")
                .getDeliveryStreamName());
    }

    @Test
    void aMissingDestinationBucketIsCreatedInTheStreamsRegion() {
        S3Destination s3 = new S3Destination();
        s3.setBucketArn("arn:aws:s3:::eu-stream-bucket");
        firehoseService.createDeliveryStream("eu-west-1", "000000000000", "eu-stream", s3, List.of(), null, null);
        firehoseService.putRecord("000000000000", "eu-west-1", "eu-stream",
                new Record("one".getBytes(StandardCharsets.UTF_8)));

        firehoseService.flush("000000000000", "eu-west-1", "eu-stream");

        verify(s3Service).createBucket("eu-stream-bucket", "eu-west-1");
    }

    @Test
    void aDestinationNamedLikeTheDefaultBucketFollowsItsStream() {
        S3Destination s3 = new S3Destination();
        s3.setBucketArn("arn:aws:s3:::floci-firehose-results");
        firehoseService.createDeliveryStream("eu-west-1", "000000000000", "eu-named", s3, List.of(), null, null);
        firehoseService.putRecord("000000000000", "eu-west-1", "eu-named",
                new Record("one".getBytes(StandardCharsets.UTF_8)));

        firehoseService.flush("000000000000", "eu-west-1", "eu-named");

        verify(s3Service).createBucket("floci-firehose-results", "eu-west-1");
    }

    @Test
    void theSharedDefaultBucketStaysInTheDefaultRegion() {
        firehoseService.createDeliveryStream("eu-west-1", "000000000000", "eu-default", null, List.of(), null, null);
        firehoseService.putRecord("000000000000", "eu-west-1", "eu-default",
                new Record("one".getBytes(StandardCharsets.UTF_8)));

        firehoseService.flush("000000000000", "eu-west-1", "eu-default");

        verify(s3Service).createInternalBucket("floci-firehose-results", "us-east-1");
    }

    @Test
    void sameNameIsIndependentForEachAccountRegionDimension() {
        List<String[]> owners = List.of(
                new String[] {"111111111111", "us-east-1"},
                new String[] {"111111111111", "eu-west-1"},
                new String[] {"222222222222", "us-east-1"},
                new String[] {"222222222222", "eu-west-1"});
        for (int i = 0; i < owners.size(); i++) {
            firehoseService.createDeliveryStream(owners.get(i)[1], owners.get(i)[0], "matrix", null,
                    List.of(), null, null);
            firehoseService.putRecord(owners.get(i)[0], owners.get(i)[1], "matrix",
                    new Record(("owner-" + i).getBytes(StandardCharsets.UTF_8)));
        }

        firehoseService.flush("111111111111", "us-east-1", "matrix");

        verify(s3Service).putObject(eq("floci-firehose-results"), anyString(),
                argThat(body -> new String(body, StandardCharsets.UTF_8).equals("owner-0\n")),
                eq(OCTET_STREAM), anyMap(), any(PutObjectOptions.class));
        verify(s3Service, times(1)).putObject(anyString(), anyString(), any(byte[].class), anyString(),
                anyMap(), any(PutObjectOptions.class));
        for (String[] owner : owners) {
            assertEquals("matrix", firehoseService.describeDeliveryStream(owner[0], owner[1], "matrix")
                    .getDeliveryStreamName());
        }
    }

    @Test
    void deliversToDefaultBucketWithAwsShapedKey() {
        firehoseService.createDeliveryStream("my-stream", null);
        putRecordsAndFlush("my-stream");

        String key = deliveredKey("floci-firehose-results");
        assertTrue(key.matches("2026/01/01/00/my-stream-1-2026-01-01-00-00-00-" + UUID_PATTERN), key);
    }

    @Test
    void staticPrefixGetsDefaultTimePrefixAppended() {
        S3Destination s3 = new S3Destination();
        s3.setBucketArn("arn:aws:s3:::custom-bucket");
        s3.setPrefix("events/data/");
        firehoseService.createDeliveryStream("my-stream", s3);
        putRecordsAndFlush("my-stream");

        String key = deliveredKey("custom-bucket");
        assertTrue(key.matches("events/data/2026/01/01/00/my-stream-1-2026-01-01-00-00-00-" + UUID_PATTERN), key);
    }

    @Test
    void customTimeZoneShiftsPrefixAndSuffix() {
        S3Destination s3 = new S3Destination();
        s3.setBucketArn("arn:aws:s3:::custom-bucket");
        s3.setCustomTimeZone("Europe/Madrid");
        firehoseService.createDeliveryStream("my-stream", s3);
        putRecordsAndFlush("my-stream");

        String key = deliveredKey("custom-bucket");
        assertTrue(key.matches("2026/01/01/01/my-stream-1-2026-01-01-01-00-00-" + UUID_PATTERN), key);
    }

    @Test
    void updateDestinationMergesCustomTimeZoneAndBumpsKeyVersion() {
        S3Destination s3 = new S3Destination();
        s3.setBucketArn("arn:aws:s3:::custom-bucket");
        s3.setCustomTimeZone("Europe/Madrid");
        firehoseService.createDeliveryStream("my-stream", s3);

        S3Destination prefixOnly = new S3Destination();
        prefixOnly.setPrefix("events/");
        firehoseService.updateDestination("my-stream", "1", "destinationId-000000000001", prefixOnly);

        DeliveryStreamDescription described = firehoseService.describeDeliveryStream("my-stream");
        assertEquals("Europe/Madrid", described.s3Destination().getCustomTimeZone());
        assertEquals("events/", described.s3Destination().getPrefix());

        S3Destination timeZoneOnly = new S3Destination();
        timeZoneOnly.setCustomTimeZone("Asia/Tokyo");
        firehoseService.updateDestination("my-stream", "2", "destinationId-000000000001", timeZoneOnly);
        assertEquals("Asia/Tokyo",
                firehoseService.describeDeliveryStream("my-stream").s3Destination().getCustomTimeZone());

        putRecordsAndFlush("my-stream");
        String key = deliveredKey("custom-bucket");
        assertTrue(key.matches("events/2026/01/01/09/my-stream-3-2026-01-01-09-00-00-" + UUID_PATTERN), key);
    }

    @Test
    void cloudWatchLoggingOptionsDefaultToDisabledAndMergeMemberWise() {
        S3Destination s3 = new S3Destination();
        s3.setBucketArn("arn:aws:s3:::logging-bucket");
        firehoseService.createDeliveryStream("logged-stream", s3);
        DeliveryStreamDescription.CloudWatchLoggingOptions logging =
                firehoseService.describeDeliveryStream("logged-stream").s3Destination().getCloudWatchLoggingOptions();
        assertEquals(Boolean.FALSE, logging.getEnabled());
        assertNull(logging.getLogGroupName());

        S3Destination enable = new S3Destination();
        enable.setCloudWatchLoggingOptions(logging(true, "group", "stream"));
        firehoseService.updateDestination("logged-stream", "1", "destinationId-000000000001", enable);

        S3Destination disableOnly = new S3Destination();
        disableOnly.setCloudWatchLoggingOptions(logging(false, null, null));
        firehoseService.updateDestination("logged-stream", "2", "destinationId-000000000001", disableOnly);

        logging = firehoseService.describeDeliveryStream("logged-stream").s3Destination().getCloudWatchLoggingOptions();
        assertEquals(Boolean.FALSE, logging.getEnabled());
        assertEquals("group", logging.getLogGroupName(), "an update naming only Enabled keeps the stored group");
        assertEquals("stream", logging.getLogStreamName());
    }

    private static final String LOG_GROUP_REQUIRED =
            "CloudWatch Log Group Name is required if CloudWatch Logging is enabled";
    private static final String LOG_STREAM_REQUIRED =
            "CloudWatch Log Stream Name is required if CloudWatch Logging is enabled";

    @Test
    void enabledLoggingRequiresTheGroupThenTheStreamName() {
        assertLoggingRefused(LOG_GROUP_REQUIRED, () -> firehoseService.createDeliveryStream("no-names",
                loggedDestination(logging(true, null, null))));
        assertLoggingRefused(LOG_STREAM_REQUIRED, () -> firehoseService.createDeliveryStream("group-only",
                loggedDestination(logging(true, "g", null))));
        assertLoggingRefused(LOG_GROUP_REQUIRED, () -> firehoseService.createDeliveryStream("empty-names",
                loggedDestination(logging(true, "", ""))));

        firehoseService.createDeliveryStream("disabled-no-names", loggedDestination(logging(false, null, null)));
        assertEquals(Boolean.FALSE, firehoseService.describeDeliveryStream("disabled-no-names")
                .s3Destination().getCloudWatchLoggingOptions().getEnabled());
    }

    @Test
    void anUpdateEnablingLoggingIsCheckedAgainstTheStoredNames() {
        S3Destination s3 = new S3Destination();
        s3.setBucketArn("arn:aws:s3:::logging-bucket");
        firehoseService.createDeliveryStream("enable-later", s3);

        assertLoggingRefused(LOG_GROUP_REQUIRED, () -> firehoseService.updateDestination("enable-later", "1",
                "destinationId-000000000001", loggedDestination(logging(true, null, null))));
        assertEquals("1", firehoseService.describeDeliveryStream("enable-later").getVersionId());

        firehoseService.updateDestination("enable-later", "1", "destinationId-000000000001",
                loggedDestination(logging(false, "g", "s")));
        firehoseService.updateDestination("enable-later", "2", "destinationId-000000000001",
                loggedDestination(logging(true, null, null)));
        DeliveryStreamDescription.CloudWatchLoggingOptions logging =
                firehoseService.describeDeliveryStream("enable-later").s3Destination().getCloudWatchLoggingOptions();
        assertEquals(Boolean.TRUE, logging.getEnabled());
        assertEquals("g", logging.getLogGroupName());
        assertEquals("s", logging.getLogStreamName());

        assertLoggingRefused(LOG_STREAM_REQUIRED, () -> firehoseService.updateDestination("enable-later", "3",
                "destinationId-000000000001", loggedDestination(logging(null, null, ""))));
        assertEquals("s", firehoseService.describeDeliveryStream("enable-later")
                .s3Destination().getCloudWatchLoggingOptions().getLogStreamName());
    }

    @Test
    void theLoggingErrorPrecedesTheBufferingHintsOne() {
        S3Destination s3 = loggedDestination(logging(true, null, null));
        DeliveryStreamDescription.BufferingHints hints = new DeliveryStreamDescription.BufferingHints();
        hints.setSizeInMBs(5);
        s3.setBufferingHints(hints);

        assertLoggingRefused(LOG_GROUP_REQUIRED, () -> firehoseService.createDeliveryStream("partial-hints", s3));
    }

    private static S3Destination loggedDestination(DeliveryStreamDescription.CloudWatchLoggingOptions logging) {
        S3Destination s3 = new S3Destination();
        s3.setBucketArn("arn:aws:s3:::logging-bucket");
        s3.setCloudWatchLoggingOptions(logging);
        return s3;
    }

    private static void assertLoggingRefused(String message, Runnable call) {
        AwsException e = assertThrows(AwsException.class, call::run);
        assertEquals("InvalidArgumentException", e.getErrorCode());
        assertEquals(message, e.getMessage());
    }

    private static DeliveryStreamDescription.CloudWatchLoggingOptions logging(Boolean enabled, String group,
                                                                             String stream) {
        DeliveryStreamDescription.CloudWatchLoggingOptions options = new DeliveryStreamDescription.CloudWatchLoggingOptions();
        options.setEnabled(enabled);
        options.setLogGroupName(group);
        options.setLogStreamName(stream);
        return options;
    }

    @Test
    void timeBasedFlushMeasuresTheIntervalFromTheBufferedRecord() {
        firehoseService.createDeliveryStream("idle-stream", null);
        Instant precedingTick = clock.instant();
        clock.advance(Duration.ofMillis(500));
        putRecords("idle-stream", 2);

        firehoseService.flushDueBuffers(precedingTick.plusSeconds(300));
        verifyNothingDelivered();

        firehoseService.flushDueBuffers(precedingTick.plusSeconds(310));
        assertEquals("{\"n\":0}\n{\"n\":1}\n", delivered("floci-firehose-results").text());
    }

    @Test
    void timeBasedFlushDeliversBufferedRecordsAfterDefaultInterval() {
        firehoseService.createDeliveryStream("idle-stream", null);
        putRecords("idle-stream", 2);

        firehoseService.flushDueBuffers(clock.instant().plusSeconds(300));

        assertEquals("{\"n\":0}\n{\"n\":1}\n", delivered("floci-firehose-results").text());
    }

    @Test
    void nextTickDeliversDueRecordsAfterSourcePollingFails() {
        AccountAwareStorageBackend<DeliveryStreamDescription> streams =
                spy(AccountAwareStorageBackend.inMemory("000000000000"));
        backends.put("firehose/streams.json", streams);
        firehoseService = newService(0);
        firehoseService.createDeliveryStream("retry-stream", null);
        putRecords("retry-stream", 5);
        clock.advance(Duration.ofMinutes(5));
        doThrow(new IllegalStateException("stream storage unavailable")).doCallRealMethod()
                .when(streams).scanAllAccountEntries(any());

        firehoseService.tickSafely();
        verify(streams).scanAllAccountEntries(any());
        verifyNothingDelivered();

        firehoseService.tickSafely();
        verify(streams, times(2)).scanAllAccountEntries(any());
        assertEquals(FIVE_RECORDS, delivered("floci-firehose-results").text());
    }

    @Test
    void timeBasedFlushHonorsStreamBufferingIntervalHint() {
        S3Destination s3 = new S3Destination();
        s3.setBucketArn("arn:aws:s3:::custom-bucket");
        DeliveryStreamDescription.BufferingHints hints = new DeliveryStreamDescription.BufferingHints();
        hints.setSizeInMBs(5);
        hints.setIntervalInSeconds(60);
        s3.setBufferingHints(hints);
        firehoseService.createDeliveryStream("hinted-stream", s3);
        putRecords("hinted-stream", 1);

        firehoseService.flushDueBuffers(clock.instant().plusSeconds(59));
        verifyNothingDelivered();

        firehoseService.flushDueBuffers(clock.instant().plusSeconds(60));
        assertEquals("{\"n\":0}\n", delivered("custom-bucket").text());
    }

    /** Matches real AWS: the volume trigger is bytes vs SizeInMBs, never a record count. */
    @Test
    void smallRecordsDoNotTriggerSizeBasedFlushRegardlessOfCount() {
        firehoseService.createDeliveryStream("trickle-stream", null);
        putRecords("trickle-stream", 20);

        verifyNothingDelivered();
    }

    @Test
    void sizeBasedFlushDeliversWhenBufferedBytesReachSizeHint() {
        S3Destination s3 = new S3Destination();
        s3.setBucketArn("arn:aws:s3:::custom-bucket");
        DeliveryStreamDescription.BufferingHints hints = new DeliveryStreamDescription.BufferingHints();
        hints.setSizeInMBs(1);
        hints.setIntervalInSeconds(300);
        s3.setBufferingHints(hints);
        firehoseService.createDeliveryStream("bulky-stream", s3);

        firehoseService.putRecord("bulky-stream", new Record(new byte[512 * 1024]));
        verifyNothingDelivered();

        firehoseService.putRecord("bulky-stream", new Record(new byte[512 * 1024]));
        // Both 512 KiB records, each followed by the newline the flush appends.
        assertEquals(2 * 512 * 1024 + 2, delivered("custom-bucket").body().length);
    }

    /** Emulator-only opt-in: flush-record-count=1 restores LocalStack-style record-at-a-time delivery. */
    @Test
    void flushRecordCountOfOneDeliversEachRecordImmediately() {
        firehoseService = newService(1);
        firehoseService.createDeliveryStream("eager-stream", null);
        firehoseService.putRecord("eager-stream", new Record("{\"n\":0}".getBytes(StandardCharsets.UTF_8)));

        assertEquals("{\"n\":0}\n", delivered("floci-firehose-results").text());
    }

    @Test
    void flushRecordCountThresholdDeliversTheWholeBuffer() {
        firehoseService = newService(3);
        firehoseService.createDeliveryStream("counted-stream", null);
        putRecords("counted-stream", 2);
        verifyNothingDelivered();

        firehoseService.putRecord("counted-stream", new Record("{\"n\":2}".getBytes(StandardCharsets.UTF_8)));

        assertEquals("{\"n\":0}\n{\"n\":1}\n{\"n\":2}\n", delivered("floci-firehose-results").text());
    }

    /** Matches real AWS: DeleteDeliveryStream discards undelivered records instead of flushing them. */
    @Test
    void deleteDeliveryStreamDiscardsBufferedRecords() {
        firehoseService.createDeliveryStream("doomed-stream", null);
        putRecords("doomed-stream", 2);

        firehoseService.deleteDeliveryStream("doomed-stream");
        firehoseService.flushDueBuffers(clock.instant().plusSeconds(301));

        verifyNothingDelivered();
    }

    @Test
    void timeBasedFlushDeliversEachBatchOnlyOnce() {
        firehoseService.createDeliveryStream("idle-stream", null);
        putRecords("idle-stream", 2);

        Instant afterInterval = clock.instant().plusSeconds(301);
        firehoseService.flushDueBuffers(afterInterval);
        firehoseService.flushDueBuffers(afterInterval.plusSeconds(301));

        verify(s3Service).putObject(anyString(), anyString(), any(byte[].class), anyString(), anyMap(),
                any(PutObjectOptions.class));
    }

    @Test
    void uncompressedDeliveryCarriesRawBytesWithNoExtensionOrContentEncoding() {
        firehoseService.createDeliveryStream("plain-stream", destination("arn:aws:s3:::custom-bucket",
                "UNCOMPRESSED"));
        putRecordsAndFlush("plain-stream");

        Delivered delivered = delivered("custom-bucket");
        // Ending in the UUID means nothing was appended to the object name.
        assertTrue(delivered.key().matches(".*-" + UUID_PATTERN), delivered.key());
        assertEquals(OCTET_STREAM, delivered.contentType());
        assertNull(delivered.contentEncoding());
        assertEquals(FIVE_RECORDS, delivered.text());
    }

    @ParameterizedTest
    @EnumSource(value = FirehoseCompression.class, names = "UNCOMPRESSED", mode = EnumSource.Mode.EXCLUDE)
    void compressedFormatsDeliverTheirOwnFramingExtensionAndContentEncoding(FirehoseCompression format)
            throws IOException {
        firehoseService.createDeliveryStream("compressed-stream",
                destination("arn:aws:s3:::custom-bucket", format.wireValue()));
        putRecordsAndFlush("compressed-stream");

        Delivered delivered = delivered("custom-bucket");
        assertTrue(delivered.key().endsWith(format.extension()), delivered.key());
        assertEquals(OCTET_STREAM, delivered.contentType());
        assertEquals(format.contentEncoding(), delivered.contentEncoding());
        assertFalse(Arrays.equals(FIVE_RECORDS.getBytes(StandardCharsets.UTF_8), delivered.body()),
                "body should not be the plain payload");
        assertEquals(FIVE_RECORDS, delivered.decoded(format));
    }

    /**
     * Verified against real AWS: FileExtension replaces the extension the
     * compression format contributes rather than being appended to it, and leaves
     * the body and its Content-Encoding alone.
     */
    @Test
    void fileExtensionReplacesTheCompressionExtension() throws IOException {
        S3Destination s3 = destination("arn:aws:s3:::custom-bucket", "GZIP");
        s3.setFileExtension(".custom.log");
        firehoseService.createDeliveryStream("ext-stream", s3);
        putRecordsAndFlush("ext-stream");

        Delivered delivered = delivered("custom-bucket");
        assertTrue(delivered.key().endsWith(".custom.log"), delivered.key());
        assertFalse(delivered.key().contains(".gz"), delivered.key());
        assertEquals("gzip", delivered.contentEncoding());
        assertEquals(FIVE_RECORDS, delivered.decoded(FirehoseCompression.GZIP));
    }

    @Test
    void fileExtensionIsAddedWhenTheStreamIsUncompressed() {
        S3Destination s3 = destination("arn:aws:s3:::custom-bucket", "UNCOMPRESSED");
        s3.setFileExtension(".custom.log");
        firehoseService.createDeliveryStream("ext-stream", s3);
        putRecordsAndFlush("ext-stream");

        Delivered delivered = delivered("custom-bucket");
        assertTrue(delivered.key().endsWith(".custom.log"), delivered.key());
        assertNull(delivered.contentEncoding());
        assertEquals(FIVE_RECORDS, delivered.text());
    }

    /** The empty string is a valid FileExtension AWS treats as "not specified". */
    @Test
    void emptyFileExtensionFallsBackToTheCompressionExtension() {
        S3Destination s3 = destination("arn:aws:s3:::custom-bucket", "GZIP");
        s3.setFileExtension("");
        firehoseService.createDeliveryStream("ext-stream", s3);
        putRecordsAndFlush("ext-stream");

        assertTrue(deliveredKey("custom-bucket").endsWith(".gz"), "expected the GZIP extension back");
    }

    /**
     * Verified against real AWS: a stream updated while records are still buffered
     * delivers them with the format in effect at delivery rather than at ingest,
     * and the key carries the version resulting from the update. AWS does not flush
     * the pending buffer early either, it keeps to the original interval.
     */
    @Test
    void compressionChangedWhileRecordsAreBufferedAppliesAtDeliveryTime() {
        firehoseService.createDeliveryStream("mid-stream", destination("arn:aws:s3:::custom-bucket", "GZIP"));
        putRecords("mid-stream", 5);

        S3Destination update = new S3Destination();
        update.setCompressionFormat("UNCOMPRESSED");
        firehoseService.updateDestination("mid-stream", "1", "destinationId-000000000001", update);
        verifyNothingDelivered();

        firehoseService.flush("mid-stream");

        Delivered delivered = delivered("custom-bucket");
        assertNull(delivered.contentEncoding());
        assertEquals(FIVE_RECORDS, delivered.text());
        assertTrue(delivered.key().contains("mid-stream-2-"), delivered.key());
    }

    @Test
    void updateDestinationMergesFileExtension() {
        firehoseService.createDeliveryStream("ext-stream", destination("arn:aws:s3:::custom-bucket", "GZIP"));

        S3Destination update = new S3Destination();
        update.setFileExtension(".custom.log");
        firehoseService.updateDestination("ext-stream", "1", "destinationId-000000000001", update);

        S3Destination described = firehoseService.describeDeliveryStream("ext-stream").s3Destination();
        assertEquals(".custom.log", described.getFileExtension());
        assertEquals("GZIP", described.getCompressionFormat());
    }

    @Test
    void partitionedRecordsWithRepeatedKeysShareOneObjectPerResolvedPrefix() {
        S3Destination s3 = destination("arn:aws:s3:::partitioned", null);
        s3.setPrefix("tenant=!{partitionKeyFromLambda:tenant}/");
        DeliveryStreamDescription.ProcessingConfiguration processing =
                new DeliveryStreamDescription.ProcessingConfiguration();
        processing.setEnabled(true);
        s3.setProcessingConfiguration(processing);
        DeliveryStreamDescription.DynamicPartitioningConfiguration partitioning =
                new DeliveryStreamDescription.DynamicPartitioningConfiguration();
        partitioning.setEnabled(true);
        s3.setDynamicPartitioningConfiguration(partitioning);
        firehoseService.createDeliveryStream("partitioned-stream", s3);
        List<byte[]> transformed = List.of(bytes("a"), bytes("b"), bytes("c"), bytes("d"));
        when(lambdaTransformer.transform(any(), anyString(), anyList(), any())).thenReturn(
                new FirehoseLambdaTransformer.Outcome(transformed,
                        List.of(Map.of("tenant", "t1"), Map.of("tenant", "t2"),
                                Map.of("tenant", "t1", "unused", "x"), Map.of("tenant", "t2")),
                        0, 0, null));
        putRecords("partitioned-stream", 4);
        firehoseService.flush("partitioned-stream");

        ArgumentCaptor<String> key = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<byte[]> body = ArgumentCaptor.forClass(byte[].class);
        verify(s3Service, times(2)).putObject(eq("partitioned"), key.capture(), body.capture(),
                anyString(), anyMap(), any(PutObjectOptions.class));
        assertTrue(key.getAllValues().get(0).startsWith("tenant=t1/"), key.getAllValues().get(0));
        assertEquals("a\nc\n", new String(body.getAllValues().get(0), StandardCharsets.UTF_8));
        assertTrue(key.getAllValues().get(1).startsWith("tenant=t2/"), key.getAllValues().get(1));
        assertEquals("b\nd\n", new String(body.getAllValues().get(1), StandardCharsets.UTF_8));
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Record payloads are arbitrary bytes, so a delivery must not round-trip them
     * through a String: that replaces every byte sequence that is not valid UTF-8.
     */
    @Test
    void recordsThatAreNotValidUtf8AreDeliveredByteForByte() {
        byte[] binary = {(byte) 0xff, (byte) 0xfe, 0x00, (byte) 0x80};
        firehoseService.createDeliveryStream("binary-stream", null);
        firehoseService.putRecord("binary-stream", new Record(binary));
        firehoseService.flush("binary-stream");

        assertArrayEquals(new byte[]{(byte) 0xff, (byte) 0xfe, 0x00, (byte) 0x80, '\n'},
                delivered("floci-firehose-results").body());
    }

    @Test
    void withoutTheAppendedNewlineRecordsAreConcatenatedVerbatimAsOnAws() {
        appendRecordNewline = false;
        firehoseService = newService(0);
        firehoseService.createDeliveryStream("verbatim-stream", null);
        for (String data : List.of("abc", "abc\n", "abc")) {
            firehoseService.putRecord("verbatim-stream", new Record(data.getBytes(StandardCharsets.UTF_8)));
        }
        firehoseService.flush("verbatim-stream");

        assertEquals("abcabc\nabc", delivered("floci-firehose-results").text());
    }

    /** A processor that gzips each record makes a multi-member gzip object, which an appended newline corrupts. */
    @Test
    void gzippedRecordsDeliveredVerbatimDecompressAsOneMultiMemberObject() throws IOException {
        appendRecordNewline = false;
        firehoseService = newService(0);
        firehoseService.createDeliveryStream("gzip-members-stream", null);
        List<String> lines = List.of("{\"n\":0}\n", "{\"n\":1}\n", "{\"n\":2}\n");
        for (String line : lines) {
            ByteArrayOutputStream member = new ByteArrayOutputStream();
            try (GZIPOutputStream gzip = new GZIPOutputStream(member)) {
                gzip.write(line.getBytes(StandardCharsets.UTF_8));
            }
            firehoseService.putRecord("gzip-members-stream", new Record(member.toByteArray()));
        }
        firehoseService.flush("gzip-members-stream");

        byte[] body = delivered("floci-firehose-results").body();
        try (GZIPInputStream gunzip = new GZIPInputStream(new ByteArrayInputStream(body))) {
            assertEquals(String.join("", lines), new String(gunzip.readAllBytes(), StandardCharsets.UTF_8));
        }
    }


    // --- Kinesis stream as source -------------------------------------------------
    //
    // A KinesisStreamAsSource delivery stream is never given records by PutRecord: on
    // real AWS the API rejects that, and everything it delivers comes from Firehose
    // reading the source stream. Recording the source and not reading it makes such a
    // stream a silent black hole -- create succeeds, describe looks healthy, nothing is
    // ever delivered.

    private static DeliveryStreamDescription.KinesisStreamSource kinesisSource(String streamName) {
        DeliveryStreamDescription.KinesisStreamSource source =
                new DeliveryStreamDescription.KinesisStreamSource();
        source.setKinesisStreamArn("arn:aws:kinesis:us-east-1:000000000000:stream/" + streamName);
        source.setRoleArn("arn:aws:iam::000000000000:role/firehose");
        return source;
    }

    private void createSourcedDeliveryStream(String deliveryStream, String sourceStream) {
        kinesisService.createStream(sourceStream, 1, "us-east-1");
        firehoseService.createDeliveryStream(deliveryStream, destination("arn:aws:s3:::sink", null),
                List.of(), "KinesisStreamAsSource", kinesisSource(sourceStream));
    }

    private void closeSourceParent() {
        kinesisService.splitShard("src-stream", "shardId-000000000000", "100", "us-east-1");
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 501})
    void terminalSourceBatchDoesNotReplayBeforeOrAfterFlushAndRecreation(int count) {
        createSourcedDeliveryStream("sourced-stream", "src-stream");
        for (int i = 0; i < count; i++) {
            kinesisService.putRecord("src-stream", "terminal".getBytes(StandardCharsets.UTF_8), "pk", "us-east-1");
        }
        closeSourceParent();
        firehoseService.pollKinesisSources();
        firehoseService.pollKinesisSources();
        firehoseService.flush("sourced-stream");
        firehoseService = newService(0);
        firehoseService.pollKinesisSources();
        firehoseService.flush("sourced-stream");
        assertEquals("terminal\n".repeat(count), delivered("sink").text());
    }

    @Test
    void terminalSourceBatchIsRereadWhenServiceIsRecreatedBeforeFlush() {
        createSourcedDeliveryStream("sourced-stream", "src-stream");
        kinesisService.putRecord("src-stream", "terminal".getBytes(StandardCharsets.UTF_8), "pk", "us-east-1");
        closeSourceParent();
        firehoseService.pollKinesisSources();
        verifyNothingDelivered();
        firehoseService = newService(0);
        firehoseService.pollKinesisSources();
        firehoseService.flush("sourced-stream");
        firehoseService.pollKinesisSources();
        firehoseService.flush("sourced-stream");
        assertEquals("terminal\n", delivered("sink").text());
    }

    @Test
    void failedTerminalFlushKeepsPendingBatchWithoutCommittingOrDuplicating() {
        createSourcedDeliveryStream("sourced-stream", "src-stream");
        kinesisService.putRecord("src-stream", "terminal".getBytes(StandardCharsets.UTF_8), "pk", "us-east-1");
        closeSourceParent();
        when(s3Service.putObject(anyString(), anyString(), any(byte[].class), anyString(),
                anyMap(), any(PutObjectOptions.class))).thenThrow(new RuntimeException("s3 unavailable"));
        firehoseService.pollKinesisSources();
        firehoseService.flush("sourced-stream");
        assertTrue(backends.get("firehose/source-iterators.json").scan(key -> true).isEmpty());
        Mockito.reset(s3Service);
        firehoseService.pollKinesisSources();
        firehoseService.flush("sourced-stream");
        firehoseService.pollKinesisSources();
        firehoseService.flush("sourced-stream");
        assertEquals("terminal\n", delivered("sink").text());
    }

    @Test
    @SuppressWarnings("unchecked")
    void committedTerminalCursorSurvivesSerializationRoundTrip() throws Exception {
        createSourcedDeliveryStream("sourced-stream", "src-stream");
        kinesisService.putRecord("src-stream", "terminal".getBytes(StandardCharsets.UTF_8), "pk", "us-east-1");
        closeSourceParent();
        firehoseService.pollKinesisSources();
        firehoseService.flush("sourced-stream");
        AccountAwareStorageBackend<Map<String, String>> cursors =
                (AccountAwareStorageBackend<Map<String, String>>) backends.get("firehose/source-iterators.json");
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        for (String key : cursors.keys()) {
            Map<String, String> restored = mapper.readValue(mapper.writeValueAsBytes(cursors.get(key).orElseThrow()),
                    new TypeReference<Map<String, String>>() {});
            cursors.put(key, restored);
        }
        assertFalse(cursors.keys().isEmpty());
        firehoseService = newService(0);
        firehoseService.pollKinesisSources();
        firehoseService.flush("sourced-stream");
        assertEquals("terminal\n", delivered("sink").text());
    }

    @Test
    void kinesisSourceRecordsAreDelivered() {
        createSourcedDeliveryStream("sourced-stream", "src-stream");
        kinesisService.putRecord("src-stream", "hello".getBytes(StandardCharsets.UTF_8), "pk", "us-east-1");

        firehoseService.pollKinesisSources();
        firehoseService.flush("sourced-stream");

        assertEquals("hello\n", delivered("sink").text());
    }

    @Test
    void kinesisSourceRecordsAreDeliveredExactlyOnce() {
        createSourcedDeliveryStream("sourced-stream", "src-stream");
        kinesisService.putRecord("src-stream", "hello".getBytes(StandardCharsets.UTF_8), "pk", "us-east-1");

        // The iterator is the checkpoint, so a second poll before the flush must not
        // re-read what the first one already buffered.
        firehoseService.pollKinesisSources();
        firehoseService.pollKinesisSources();
        firehoseService.flush("sourced-stream");

        assertEquals("hello\n", delivered("sink").text());
    }

    @Test
    void kinesisSourcePollingResumesAfterAFlush() {
        createSourcedDeliveryStream("sourced-stream", "src-stream");
        kinesisService.putRecord("src-stream", "first".getBytes(StandardCharsets.UTF_8), "pk", "us-east-1");
        firehoseService.pollKinesisSources();
        firehoseService.flush("sourced-stream");

        kinesisService.putRecord("src-stream", "second".getBytes(StandardCharsets.UTF_8), "pk", "us-east-1");
        firehoseService.pollKinesisSources();
        firehoseService.flush("sourced-stream");

        ArgumentCaptor<byte[]> body = ArgumentCaptor.forClass(byte[].class);
        verify(s3Service, Mockito.times(2)).putObject(anyString(), anyString(), body.capture(), anyString(),
                anyMap(), any(PutObjectOptions.class));
        assertEquals(List.of("first\n", "second\n"),
                body.getAllValues().stream().map(b -> new String(b, StandardCharsets.UTF_8)).toList());
    }

    @Test
    void kinesisSourceDoesNotBackfillRecordsFromBeforeDeliveryStart() {
        kinesisService.createStream("src-stream", 1, "us-east-1");
        kinesisService.putRecord("src-stream", "old".getBytes(StandardCharsets.UTF_8), "pk", "us-east-1");
        DeliveryStreamDescription.KinesisStreamSource source = kinesisSource("src-stream");
        // Attaching Firehose to a stream that already holds records does not replay them;
        // delivery starts at DeliveryStartTimestamp.
        source.setDeliveryStartTimestamp(Instant.now().plusSeconds(3600));
        firehoseService.createDeliveryStream("sourced-stream", destination("arn:aws:s3:::sink", null),
                List.of(), "KinesisStreamAsSource", source);

        firehoseService.pollKinesisSources();
        firehoseService.flush("sourced-stream");

        verifyNothingDelivered();
    }

    @Test
    void deliveryStreamWithNoKinesisSourceIsUnaffectedByPolling() {
        firehoseService.createDeliveryStream("plain-stream", destination("arn:aws:s3:::sink", null));

        firehoseService.pollKinesisSources();
        firehoseService.flush("plain-stream");

        verifyNothingDelivered();
    }

    @Test
    void kinesisSourceCheckpointSurvivesARestart() {
        createSourcedDeliveryStream("sourced-stream", "src-stream");
        kinesisService.putRecord("src-stream", "hello".getBytes(StandardCharsets.UTF_8), "pk", "us-east-1");
        firehoseService.pollKinesisSources();
        firehoseService.flush("sourced-stream");

        // Restart: a fresh service over the same storage, the way the emulator comes back
        // up against its persisted state. The delivery stream and the source stream's
        // records both survive, so an in-memory-only checkpoint would rebuild the iterator
        // from DeliveryStartTimestamp and deliver "hello" to S3 a second time.
        firehoseService = newService(0);
        firehoseService.pollKinesisSources();
        firehoseService.flush("sourced-stream");

        assertEquals("hello\n", delivered("sink").text());
    }

    @Test
    void kinesisSourceRecordsBufferedButNeverFlushedSurviveARestart() {
        createSourcedDeliveryStream("sourced-stream", "src-stream");
        kinesisService.putRecord("src-stream", "hello".getBytes(StandardCharsets.UTF_8), "pk", "us-east-1");

        // Poll, then crash. The record is in the in-memory buffer and no flush has run,
        // so nothing reached S3 and nothing in memory survives.
        firehoseService.pollKinesisSources();
        verifyNothingDelivered();

        // Restart. A checkpoint persisted at poll time would already have recorded the
        // record as consumed, and the restored poller would skip past it forever --
        // silent, permanent loss. Committing the checkpoint only on a successful flush
        // means the restored poller reads it again and delivers it.
        firehoseService = newService(0);
        firehoseService.pollKinesisSources();
        firehoseService.flush("sourced-stream");

        assertEquals("hello\n", delivered("sink").text());
    }

    @Test
    void aFailedDeliveryLeavesTheSourceCheckpointUncommitted() {
        createSourcedDeliveryStream("sourced-stream", "src-stream");
        kinesisService.putRecord("src-stream", "hello".getBytes(StandardCharsets.UTF_8), "pk", "us-east-1");
        when(s3Service.putObject(anyString(), anyString(), any(byte[].class), anyString(),
                anyMap(), any(PutObjectOptions.class))).thenThrow(new RuntimeException("s3 unavailable"));

        firehoseService.pollKinesisSources();
        firehoseService.flush("sourced-stream");

        // The write failed, so the record is not durable and the checkpoint must not have
        // moved: once S3 is back, the next poll has to read it again.
        Mockito.reset(s3Service);
        firehoseService.pollKinesisSources();
        firehoseService.flush("sourced-stream");

        assertEquals("hello\n", delivered("sink").text());
    }

    @Test
    void aFailedDeliveryRestoresTheBatchAheadOfRecordsAddedDuringDelivery() {
        firehoseService.createDeliveryStream("retry-stream", destination("arn:aws:s3:::sink", null));
        firehoseService.putRecord("retry-stream", new Record("first".getBytes(StandardCharsets.UTF_8)));
        firehoseService.putRecord("retry-stream", new Record("second".getBytes(StandardCharsets.UTF_8)));
        AtomicBoolean s3Down = new AtomicBoolean(true);
        when(s3Service.putObject(anyString(), anyString(), any(byte[].class), anyString(),
                anyMap(), any(PutObjectOptions.class))).thenAnswer(invocation -> {
            if (s3Down.getAndSet(false)) {
                firehoseService.putRecord("retry-stream", new Record("third".getBytes(StandardCharsets.UTF_8)));
                throw new RuntimeException("s3 unavailable");
            }
            return null;
        });

        firehoseService.flush("retry-stream");
        firehoseService.flush("retry-stream");

        assertEquals("first\nsecond\nthird\n", delivered("sink", 2).text());
    }

    @Test
    void aRestoredBatchIsRetriedOnTheNextScheduledFlush() {
        firehoseService.createDeliveryStream("retry-stream", destination("arn:aws:s3:::sink", null));
        firehoseService.putRecord("retry-stream", new Record("first".getBytes(StandardCharsets.UTF_8)));
        AtomicBoolean s3Down = new AtomicBoolean(true);
        when(s3Service.putObject(anyString(), anyString(), any(byte[].class), anyString(),
                anyMap(), any(PutObjectOptions.class))).thenAnswer(invocation -> {
            if (s3Down.getAndSet(false)) {
                // A record arrives while the write is in flight; it must not push the
                // restored batch's buffering start forward.
                clock.advance(Duration.ofSeconds(1));
                firehoseService.putRecord("retry-stream", new Record("second".getBytes(StandardCharsets.UTF_8)));
                throw new RuntimeException("s3 unavailable");
            }
            return null;
        });
        clock.advance(Duration.ofSeconds(300));
        firehoseService.flushDueBuffers(clock.instant());
        verify(s3Service, times(1)).putObject(anyString(), anyString(), any(byte[].class), anyString(),
                anyMap(), any(PutObjectOptions.class));

        clock.advance(Duration.ofSeconds(10));
        firehoseService.flushDueBuffers(clock.instant());

        assertEquals("first\nsecond\n", delivered("sink", 2).text());
    }

    @Test
    void aSuccessfulDeliveryClearsOnlyTheRecordsItWrote() {
        firehoseService.createDeliveryStream("keep-stream", destination("arn:aws:s3:::sink", null));
        firehoseService.putRecord("keep-stream", new Record("first".getBytes(StandardCharsets.UTF_8)));
        AtomicBoolean firstWrite = new AtomicBoolean(true);
        when(s3Service.putObject(anyString(), anyString(), any(byte[].class), anyString(),
                anyMap(), any(PutObjectOptions.class))).thenAnswer(invocation -> {
            if (firstWrite.getAndSet(false)) {
                firehoseService.putRecord("keep-stream", new Record("second".getBytes(StandardCharsets.UTF_8)));
            }
            return null;
        });

        firehoseService.flush("keep-stream");
        assertEquals("first\n", delivered("sink").text());

        firehoseService.flush("keep-stream");
        assertEquals("second\n", delivered("sink", 2).text());
    }

    @Test
    void aLaterFlushCannotCommitItsCheckpointWhileAnEarlierBatchIsUnresolved() throws Exception {
        // A spy, so one poll can be parked between reading its page and buffering it.
        firehoseService = newService(0, Mockito::spy);
        createSourcedDeliveryStream("sourced-stream", "src-stream");
        kinesisService.putRecord("src-stream", "first".getBytes(StandardCharsets.UTF_8), "pk", "us-east-1");
        firehoseService.pollKinesisSources();

        // The first S3 write parks until released and then fails, like a slow S3 that
        // eventually answers with an error. Later writes succeed.
        CompletableFuture<Thread> firstWriter = new CompletableFuture<>();
        CountDownLatch releaseFirstWrite = new CountDownLatch(1);
        AtomicBoolean firstWrite = new AtomicBoolean(true);
        when(s3Service.putObject(anyString(), anyString(), any(byte[].class), anyString(),
                anyMap(), any(PutObjectOptions.class))).thenAnswer(invocation -> {
            if (firstWrite.getAndSet(false)) {
                firstWriter.complete(Thread.currentThread());
                releaseFirstWrite.await();
                throw new RuntimeException("s3 unavailable");
            }
            return null;
        });
        // The next poll parks once it has read its page, before it buffers the records
        // and advances the pending checkpoint past them.
        kinesisService.putRecord("src-stream", "second".getBytes(StandardCharsets.UTF_8), "pk", "us-east-1");
        CountDownLatch pollRead = new CountDownLatch(1);
        CountDownLatch resumePoll = new CountDownLatch(1);
        doAnswer(invocation -> {
            Object page = invocation.callRealMethod();
            pollRead.countDown();
            resumePoll.await();
            return page;
        }).when(kinesisService).getRecordsForAccount(anyString(), anyString(), any(), anyString());

        ExecutorService pool = Executors.newFixedThreadPool(3);
        try {
            // P reads "second" from the position "first" was polled to, then parks.
            Future<?> poll = pool.submit(firehoseService::pollKinesisSources);
            assertTrue(pollRead.await(2, TimeUnit.SECONDS), "the poll must read its page");
            // A takes "first" with its checkpoint and parks inside the S3 write.
            Future<?> flushA = pool.submit(() -> firehoseService.flush("sourced-stream"));
            Thread firstFlushThread = firstWriter.get(2, TimeUnit.SECONDS);
            // P buffers "second" and leaves a checkpoint past both records pending.
            resumePoll.countDown();
            poll.get(2, TimeUnit.SECONDS);
            // B finds "second" buffered while A still owes "first" to S3.
            AtomicReference<Thread> bThread = new AtomicReference<>();
            Future<?> flushB = pool.submit(() -> {
                bThread.set(Thread.currentThread());
                firehoseService.flush("sourced-stream");
            });
            ThreadStates.awaitBlockedBehind(bThread::get, firstFlushThread, flushB, Duration.ofSeconds(5));

            // Committing B's checkpoint now would persist a position past "first" while
            // "first" is not durable: a restart before A's retry would skip it forever.
            assertTrue(durableCheckpoint("sourced-stream").isEmpty(),
                    "no checkpoint may be committed while an earlier batch is unresolved");
            verify(s3Service, times(1)).putObject(anyString(), anyString(), any(byte[].class), anyString(),
                    anyMap(), any(PutObjectOptions.class));

            releaseFirstWrite.countDown();
            flushA.get(2, TimeUnit.SECONDS);
            flushB.get(2, TimeUnit.SECONDS);
        } finally {
            resumePoll.countDown();
            releaseFirstWrite.countDown();
            pool.shutdownNow();
        }
        // A's failure hands "first" back ahead of "second"; B then delivers both.
        assertEquals("first\nsecond\n", delivered("sink", 2).text());

        // Restart: the committed checkpoint covers exactly what reached S3, so nothing
        // is re-read and nothing is skipped.
        firehoseService = newService(0);
        firehoseService.pollKinesisSources();
        firehoseService.flush("sourced-stream");
        verify(s3Service, times(2)).putObject(anyString(), anyString(), any(byte[].class), anyString(),
                anyMap(), any(PutObjectOptions.class));
    }

    @Test
    void aMissingSourceStreamDoesNotStopOtherStreamsFromPolling() {
        // No createStream for "gone-stream": describeStream throws ResourceNotFound.
        firehoseService.createDeliveryStream("broken-stream", destination("arn:aws:s3:::sink", null),
                List.of(), "KinesisStreamAsSource", kinesisSource("gone-stream"));
        createSourcedDeliveryStream("sourced-stream", "src-stream");
        kinesisService.putRecord("src-stream", "hello".getBytes(StandardCharsets.UTF_8), "pk", "us-east-1");

        firehoseService.pollKinesisSources();
        firehoseService.flush("sourced-stream");

        assertEquals("hello\n", delivered("sink").text());
    }
}
