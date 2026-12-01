package io.floci.aws.services.transcribe;

import com.fasterxml.jackson.core.type.TypeReference;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.transcribe.model.TranscriptionJob;
import io.floci.aws.services.transcribe.model.VocabularyInfo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class TranscribeServiceTest {

    private static final String DEFAULT_ACCOUNT = "000000000000";
    private static final String DEFAULT_REGION = "us-east-1";

    private final AtomicReference<String> account = new AtomicReference<>(DEFAULT_ACCOUNT);
    private final AtomicReference<String> region = new AtomicReference<>(DEFAULT_REGION);
    private AccountAwareStorageBackend<VocabularyInfo> vocabularyStore;
    private TranscribeService service;

    @BeforeEach
    void setUp() {
        RegionResolver resolver = mock(RegionResolver.class);
        when(resolver.getAccountId()).thenAnswer(ignored -> account.get());
        when(resolver.getRegion()).thenAnswer(ignored -> region.get());
        when(resolver.getDefaultAccountId()).thenReturn(DEFAULT_ACCOUNT);
        when(resolver.getDefaultRegion()).thenReturn(DEFAULT_REGION);

        StorageFactory storageFactory = new StorageFactory(null, null) {
            @Override
            public <V> AccountAwareStorageBackend<V> create(String serviceName, String fileName,
                                                            TypeReference<Map<String, V>> typeReference) {
                @SuppressWarnings("unchecked")
                AccountAwareStorageBackend<V> result =
                        (AccountAwareStorageBackend<V>) (AccountAwareStorageBackend<?>) TranscribeServiceTest.this.vocabularyStore;
                return result;
            }
        };
        vocabularyStore = AccountAwareStorageBackend.inMemory(DEFAULT_ACCOUNT);
        service = new TranscribeService(storageFactory, resolver);
        service.initializeStorage();
    }

    @Test
    void sameNameJobsAreIsolatedByAccountAndRegion() {
        service.startTranscriptionJob("shared-job", "s3://bucket/one.wav", "en-US", "wav");

        account.set("111111111111");
        region.set("eu-west-1");
        service.startTranscriptionJob("shared-job", "s3://bucket/two.wav", "en-US", "wav");

        assertEquals("s3://bucket/two.wav",
                service.getTranscriptionJob("shared-job").media().mediaFileUri());
        assertEquals(1, service.listTranscriptionJobs(null, null, null, null).summaries().size());

        account.set(DEFAULT_ACCOUNT);
        region.set(DEFAULT_REGION);
        assertEquals("s3://bucket/one.wav",
                service.getTranscriptionJob("shared-job").media().mediaFileUri());
    }

    @Test
    void sameNameVocabulariesAreIsolatedByAccountAndRegion() {
        service.createVocabulary("shared-vocabulary", "en-US");

        account.set("111111111111");
        region.set("eu-west-1");
        service.createVocabulary("shared-vocabulary", "de-DE");

        assertEquals("de-DE", service.getVocabulary("shared-vocabulary").languageCode());
        assertEquals(1, service.listVocabularies(null, null, null, null).vocabularies().size());

        account.set(DEFAULT_ACCOUNT);
        region.set(DEFAULT_REGION);
        assertEquals("en-US", service.getVocabulary("shared-vocabulary").languageCode());
    }

    @Test
    void legacyVocabularyIsVisibleOnlyInDefaultAccountAndRegion() {
        vocabularyStore.put("legacy-vocabulary",
                new VocabularyInfo("legacy-vocabulary", "en-US", "READY", 1L, null));

        assertEquals(1, service.listVocabularies(null, null, null, null).vocabularies().size());
        assertEquals("en-US", service.getVocabulary("legacy-vocabulary").languageCode());

        account.set("111111111111");
        region.set("eu-west-1");
        assertThrows(AwsException.class, () -> service.getVocabulary("legacy-vocabulary"));
        assertTrue(service.listVocabularies(null, null, null, null).vocabularies().isEmpty());

        account.set(DEFAULT_ACCOUNT);
        region.set("eu-west-1");
        assertThrows(AwsException.class, () -> service.getVocabulary("legacy-vocabulary"));
    }

    @Test
    void accountPrefixedLegacyVocabularyMigratesForNonDefaultAccount() {
        vocabularyStore.putForAccount("111111111111", "legacy-vocabulary",
                new VocabularyInfo("legacy-vocabulary", "en-US", "READY", 1L, null));
        account.set("111111111111");
        region.set("eu-west-1");

        assertEquals("en-US", service.getVocabulary("legacy-vocabulary").languageCode());
        assertEquals(1, service.listVocabularies(null, null, null, null).vocabularies().size());
        assertTrue(vocabularyStore.getForAccount("111111111111", "legacy-vocabulary").isEmpty());
        assertTrue(vocabularyStore.getForAccount("111111111111", "eu-west-1/legacy-vocabulary").isPresent());

        service.deleteVocabulary("legacy-vocabulary");
        assertThrows(AwsException.class, () -> service.getVocabulary("legacy-vocabulary"));
    }

    @Test
    void tagsGivenOnCreateAreListedAndCanBeChanged() {
        String jobArn = "arn:aws:transcribe:us-east-1:000000000000:transcription-job/tagged-job";
        String vocabularyArn = "arn:aws:transcribe:us-east-1:000000000000:vocabulary/tagged-vocabulary";

        TranscriptionJob job = service.startTranscriptionJob("tagged-job", "s3://bucket/one.wav", "en-US", "wav",
                Map.of("team", "red"));
        service.createVocabulary("tagged-vocabulary", "en-US", Map.of("team", "red"));

        assertEquals(List.of(new TranscriptionJob.Tag("team", "red")), job.tags());
        assertEquals(Map.of("team", "red"), service.listTagsForResource(jobArn));
        assertEquals(Map.of("team", "red"), service.listTagsForResource(vocabularyArn));

        service.tagResource(jobArn, Map.of("env", "dev"));
        service.tagResource(vocabularyArn, Map.of("env", "dev"));
        service.untagResource(jobArn, List.of("team"));
        service.untagResource(vocabularyArn, List.of("team"));

        assertEquals(Map.of("env", "dev"), service.listTagsForResource(jobArn));
        assertEquals(Map.of("env", "dev"), service.listTagsForResource(vocabularyArn));
        assertEquals(List.of(new TranscriptionJob.Tag("env", "dev")),
                service.getTranscriptionJob("tagged-job").tags());
    }

    @Test
    void vocabularyTagsAreKeptOnItsRecordAndLeftOutOfResponses() {
        VocabularyInfo created = service.createVocabulary("one-record", "en-US", Map.of("team", "red"));

        assertNull(created.tags());
        assertNull(service.getVocabulary("one-record").tags());
        assertNull(service.listVocabularies(null, null, null, null).vocabularies().getFirst().tags());
        assertEquals(Map.of("team", "red"),
                vocabularyStore.getForAccount(DEFAULT_ACCOUNT, "us-east-1/one-record").orElseThrow().tags());
    }

    @Test
    void deletedVocabularyLosesItsTags() {
        String vocabularyArn = "arn:aws:transcribe:us-east-1:000000000000:vocabulary/recreated";
        service.createVocabulary("recreated", "en-US", Map.of("team", "red"));
        service.deleteVocabulary("recreated");
        service.createVocabulary("recreated", "en-US");

        assertTrue(service.listTagsForResource(vocabularyArn).isEmpty());
    }

    @Test
    void taggingRejectsMissingAndMalformedResources() {
        AwsException missing = assertThrows(AwsException.class, () -> service.listTagsForResource(
                "arn:aws:transcribe:us-east-1:000000000000:vocabulary/missing"));
        AwsException otherRegion = assertThrows(AwsException.class, () -> service.listTagsForResource(
                "arn:aws:transcribe:eu-west-1:000000000000:vocabulary/missing"));
        AwsException malformed = assertThrows(AwsException.class, () -> service.listTagsForResource("not-an-arn"));
        AwsException noName = assertThrows(AwsException.class, () -> service.listTagsForResource(
                "arn:aws:transcribe:us-east-1:000000000000:vocabulary"));
        AwsException otherPartition = assertThrows(AwsException.class, () -> service.listTagsForResource(
                "arn:aws-cn:transcribe:us-east-1:000000000000:vocabulary/missing"));

        assertEquals("NotFoundException", missing.getErrorCode());
        assertEquals("NotFoundException", otherRegion.getErrorCode());
        assertEquals("BadRequestException", malformed.getErrorCode());
        assertEquals("BadRequestException", noName.getErrorCode());
        assertEquals("BadRequestException", otherPartition.getErrorCode());
    }

    @Test
    void tagsAreCappedInCountAndLength() {
        String vocabularyArn = "arn:aws:transcribe:us-east-1:000000000000:vocabulary/capped";
        Map<String, String> fifty = new LinkedHashMap<>();
        for (int index = 0; index < 50; index++) {
            fifty.put("key-" + index, "value");
        }
        service.createVocabulary("capped", "en-US", fifty);

        AwsException tooMany = assertThrows(AwsException.class,
                () -> service.tagResource(vocabularyArn, Map.of("one-more", "value")));
        AwsException longKey = assertThrows(AwsException.class,
                () -> service.tagResource(vocabularyArn, Map.of("k".repeat(129), "value")));
        AwsException longValue = assertThrows(AwsException.class,
                () -> service.tagResource(vocabularyArn, Map.of("key-0", "v".repeat(257))));

        assertEquals("LimitExceededException", tooMany.getErrorCode());
        assertEquals("BadRequestException", longKey.getErrorCode());
        assertEquals("BadRequestException", longValue.getErrorCode());
        assertEquals(fifty, service.listTagsForResource(vocabularyArn));

        service.tagResource(vocabularyArn, Map.of("key-0", "changed"));
        assertEquals("changed", service.listTagsForResource(vocabularyArn).get("key-0"));
    }

    @Test
    void tagKeysWithTheReservedAwsPrefixAreRejected() {
        String vocabularyArn = "arn:aws:transcribe:us-east-1:000000000000:vocabulary/reserved";
        service.createVocabulary("reserved", "en-US");

        AwsException onTag = assertThrows(AwsException.class,
                () -> service.tagResource(vocabularyArn, Map.of("aws:team", "speech")));
        AwsException onCreateVocabulary = assertThrows(AwsException.class,
                () -> service.createVocabulary("reserved-two", "en-US", Map.of("AWS:team", "speech")));
        AwsException onStartJob = assertThrows(AwsException.class, () -> service.startTranscriptionJob(
                "reserved-job", "s3://bucket/one.wav", "en-US", "wav", Map.of("aws:team", "speech")));

        assertEquals("BadRequestException", onTag.getErrorCode());
        assertEquals("BadRequestException", onCreateVocabulary.getErrorCode());
        assertEquals("BadRequestException", onStartJob.getErrorCode());
        assertTrue(service.listTagsForResource(vocabularyArn).isEmpty());
        assertThrows(AwsException.class, () -> service.getVocabulary("reserved-two"));
        assertThrows(AwsException.class, () -> service.getTranscriptionJob("reserved-job"));
    }

    @Test
    void storedTagsAreReadInTheAccountAndRegionOfTheArn() {
        account.set("111111111111");
        region.set("eu-west-1");
        service.startTranscriptionJob("iam-job", "s3://bucket/one.wav", "en-US", "wav", Map.of("team", "red"));
        service.createVocabulary("iam-vocabulary", "en-US", Map.of("team", "blue"));

        account.set(DEFAULT_ACCOUNT);
        region.set(DEFAULT_REGION);

        assertEquals(Map.of("team", "red"),
                service.storedTags("arn:aws:transcribe:eu-west-1:111111111111:transcription-job/iam-job"));
        assertEquals(Map.of("team", "blue"),
                service.storedTags("arn:aws:transcribe:eu-west-1:111111111111:vocabulary/iam-vocabulary"));
        assertTrue(service.storedTags("arn:aws:transcribe:us-east-1:000000000000:vocabulary/iam-vocabulary")
                .isEmpty());
        assertTrue(service.storedTags("not-an-arn").isEmpty());
    }

    @Test
    void nullStorageFactoryUsesAnInMemoryVocabularyStore() {
        TranscribeService serviceWithoutFactory = new TranscribeService(null,
                new RegionResolver(DEFAULT_REGION, DEFAULT_ACCOUNT));
        serviceWithoutFactory.initializeStorage();

        assertEquals("READY", serviceWithoutFactory.createVocabulary("memory-vocabulary", "en-US")
                .vocabularyState());
    }
}
