package io.floci.aws.services.transcribe;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.transcribe.model.TranscriptionJob;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class TranscribeServiceTest {

    private static final String DEFAULT_ACCOUNT = "000000000000";
    private static final String DEFAULT_REGION = "us-east-1";
    private static final VocabularyService.Terms PHRASES =
            new VocabularyService.Terms(List.of("Los-Angeles"), null, null, null);

    private final AtomicReference<String> account = new AtomicReference<>(DEFAULT_ACCOUNT);
    private final AtomicReference<String> region = new AtomicReference<>(DEFAULT_REGION);
    private VocabularyService vocabularies;
    private TranscribeService service;

    @BeforeEach
    void setUp() {
        RegionResolver resolver = mock(RegionResolver.class);
        when(resolver.getAccountId()).thenAnswer(ignored -> account.get());
        when(resolver.getRegion()).thenAnswer(ignored -> region.get());
        when(resolver.getDefaultAccountId()).thenReturn(DEFAULT_ACCOUNT);
        when(resolver.getDefaultRegion()).thenReturn(DEFAULT_REGION);

        vocabularies = VocabularyServiceFixture.service(new InMemoryStorageFactory(DEFAULT_ACCOUNT), resolver);
        service = new TranscribeService(resolver, vocabularies);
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
    void tagsGivenOnCreateAreListedAndCanBeChanged() {
        String jobArn = "arn:aws:transcribe:us-east-1:000000000000:transcription-job/tagged-job";
        String vocabularyArn = "arn:aws:transcribe:us-east-1:000000000000:vocabulary/tagged-vocabulary";

        TranscriptionJob job = service.startTranscriptionJob("tagged-job", "s3://bucket/one.wav", "en-US", "wav",
                Map.of("team", "red"));
        createVocabulary("tagged-vocabulary", Map.of("team", "red"));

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
    void deletedVocabularyLosesItsTags() {
        String vocabularyArn = "arn:aws:transcribe:us-east-1:000000000000:vocabulary/recreated";
        createVocabulary("recreated", Map.of("team", "red"));
        vocabularies.delete(VocabularyKind.VOCABULARY, "recreated");
        createVocabulary("recreated", Map.of());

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

        assertEquals("BadRequestException", missing.getErrorCode());
        assertEquals("BadRequestException", otherRegion.getErrorCode());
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
        createVocabulary("capped", fifty);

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
        createVocabulary("reserved", Map.of());

        AwsException onTag = assertThrows(AwsException.class,
                () -> service.tagResource(vocabularyArn, Map.of("aws:team", "speech")));
        AwsException onCreateVocabulary = assertThrows(AwsException.class,
                () -> createVocabulary("reserved-two", Map.of("AWS:team", "speech")));
        AwsException onStartJob = assertThrows(AwsException.class, () -> service.startTranscriptionJob(
                "reserved-job", "s3://bucket/one.wav", "en-US", "wav", Map.of("aws:team", "speech")));

        assertEquals("BadRequestException", onTag.getErrorCode());
        assertEquals("BadRequestException", onCreateVocabulary.getErrorCode());
        assertEquals("BadRequestException", onStartJob.getErrorCode());
        assertTrue(service.listTagsForResource(vocabularyArn).isEmpty());
        assertThrows(AwsException.class, () -> vocabularies.get(VocabularyKind.VOCABULARY, "reserved-two"));
        assertThrows(AwsException.class, () -> service.getTranscriptionJob("reserved-job"));
    }

    @Test
    void storedTagsAreReadInTheAccountAndRegionOfTheArn() {
        account.set("111111111111");
        region.set("eu-west-1");
        service.startTranscriptionJob("iam-job", "s3://bucket/one.wav", "en-US", "wav", Map.of("team", "red"));
        createVocabulary("iam-vocabulary", Map.of("team", "blue"));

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
    void theTagsOfEveryKindOfVocabularyAreItsOwn() {
        vocabularies.create(VocabularyKind.VOCABULARY, "shared", "en-US", PHRASES, Map.of("kind", "vocabulary"));
        vocabularies.create(VocabularyKind.FILTER, "shared", "en-US", PHRASES, Map.of("kind", "filter"));
        String filter = "arn:aws:transcribe:us-east-1:000000000000:vocabulary-filter/shared";
        service.tagResource(filter, Map.of("env", "dev"));

        assertEquals(Map.of("kind", "filter", "env", "dev"), service.listTagsForResource(filter));
        assertEquals(Map.of("kind", "filter", "env", "dev"), service.storedTags(filter));
        assertEquals(Map.of("kind", "vocabulary"),
                service.listTagsForResource("arn:aws:transcribe:us-east-1:000000000000:vocabulary/shared"));
        AwsException missing = assertThrows(AwsException.class, () -> service.listTagsForResource(
                "arn:aws:transcribe:us-east-1:000000000000:medical-vocabulary/shared"));
        assertEquals("The requested vocabulary couldn't be found. Check the vocabulary name and try your"
                + " request again.", missing.getMessage());
    }

    private void createVocabulary(String name, Map<String, String> tags) {
        vocabularies.create(VocabularyKind.VOCABULARY, name, "en-US", PHRASES, tags);
    }
}
