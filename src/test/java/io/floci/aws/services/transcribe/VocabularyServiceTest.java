package io.floci.aws.services.transcribe;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.aws.services.transcribe.VocabularyService.Terms;
import io.floci.aws.services.transcribe.model.VocabularyInfo;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class VocabularyServiceTest {

    private static final String DEFAULT_ACCOUNT = "000000000000";
    private static final String OTHER_ACCOUNT = "111111111111";
    private static final String TABLE = "Phrase\tSoundsLike\tIPA\tDisplayAs\n";
    private static final Terms PHRASES = new Terms(List.of("Los-Angeles", "C.L.I."), null, null, null);

    private final AtomicReference<String> account = new AtomicReference<>(DEFAULT_ACCOUNT);
    private final AtomicReference<String> region = new AtomicReference<>("us-east-1");
    private final InMemoryStorageFactory storage = new InMemoryStorageFactory(DEFAULT_ACCOUNT);
    private final InMemoryStorage<String, VocabularyInfo> stored = new InMemoryStorage<>();
    private final AccountAwareStorageBackend<VocabularyInfo> vocabularyStore =
            new AccountAwareStorageBackend<>(stored, null, DEFAULT_ACCOUNT);
    private final S3Service s3 = mock(S3Service.class);
    private final RegionResolver regions = mock(RegionResolver.class);
    private VocabularyService service;

    @BeforeEach
    void setUp() {
        when(regions.getAccountId()).thenAnswer(ignored -> account.get());
        when(regions.getRegion()).thenAnswer(ignored -> region.get());
        when(regions.getDefaultAccountId()).thenReturn(DEFAULT_ACCOUNT);
        when(regions.getDefaultRegion()).thenReturn("us-east-1");
        when(s3.findBucketRegion("terms")).thenReturn(Optional.of("us-east-1"));
        when(s3.findBucketRegion("theirs")).thenReturn(Optional.of("us-east-1"));
        when(s3.ownsBucket("terms")).thenReturn(true);
        when(s3.ownsBucket("abroad")).thenReturn(true);
        when(s3.findBucketRegion("abroad")).thenReturn(Optional.of("eu-west-1"));
        storage.withStore("transcribe-vocabularies.json", vocabularyStore);
        service = VocabularyServiceFixture.service(storage, regions, s3);
    }

    @Test
    void vocabulariesOfEachKindAccountAndRegionAreApartAndSurviveARestart() {
        create(VocabularyKind.VOCABULARY, "shared", "en-US");
        create(VocabularyKind.FILTER, "shared", "fr-FR");
        account.set(OTHER_ACCOUNT);
        region.set("eu-west-1");
        create(VocabularyKind.VOCABULARY, "shared", "de-DE");
        assertEquals("de-DE", service.get(VocabularyKind.VOCABULARY, "shared").languageCode());
        assertEquals(1, names(null, null).size());

        account.set(DEFAULT_ACCOUNT);
        region.set("us-east-1");
        VocabularyService restarted = VocabularyServiceFixture.service(storage, regions);
        assertEquals("en-US", restarted.get(VocabularyKind.VOCABULARY, "shared").languageCode());
        assertEquals("fr-FR", restarted.get(VocabularyKind.FILTER, "shared").languageCode());
        restarted.delete(VocabularyKind.VOCABULARY, "shared");
        assertThrows(AwsException.class, () -> service.get(VocabularyKind.VOCABULARY, "shared"));
        assertEquals("fr-FR", service.get(VocabularyKind.FILTER, "shared").languageCode());
    }

    @Test
    void aVocabularyStoredUnderItsNameAloneBelongsToTheDefaultAccountAndRegion() {
        stored.put("legacy", legacy());
        account.set(OTHER_ACCOUNT);
        region.set("eu-west-1");
        assertThrows(AwsException.class, () -> service.get(VocabularyKind.VOCABULARY, "legacy"));
        assertEquals(List.of(), names(null, null));

        account.set(DEFAULT_ACCOUNT);
        assertThrows(AwsException.class, () -> service.get(VocabularyKind.VOCABULARY, "legacy"));
        region.set("us-east-1");
        assertEquals(List.of("legacy"), names(null, null));
        VocabularyInfo legacy = service.get(VocabularyKind.VOCABULARY, "legacy");
        assertEquals("en-US", legacy.languageCode());
        assertEquals(Optional.empty(), service.downloadUri(VocabularyKind.VOCABULARY, "legacy"));
    }

    @Test
    void aVocabularyOfAnotherAccountStoredUnderItsNameAloneMovesToTheRegionAskedFor() {
        vocabularyStore.putForAccount(OTHER_ACCOUNT, "legacy", legacy());
        account.set(OTHER_ACCOUNT);
        region.set("eu-west-1");

        assertEquals("en-US", service.get(VocabularyKind.VOCABULARY, "legacy").languageCode());
        assertEquals(List.of("legacy"), names(null, null));
        assertTrue(vocabularyStore.getForAccount(OTHER_ACCOUNT, "legacy").isEmpty());
        service.delete(VocabularyKind.VOCABULARY, "legacy");
        assertThrows(AwsException.class, () -> service.get(VocabularyKind.VOCABULARY, "legacy"));
    }

    @Test
    void anUpdateReplacesTheTermsAndKeepsTheTags() {
        service.create(VocabularyKind.FILTER, "words", "en-US", PHRASES, Map.of("team", "red"));
        service.update(VocabularyKind.FILTER, "words", null, new Terms(List.of("worse", "worst"), null, null, null));

        VocabularyInfo updated = service.get(VocabularyKind.FILTER, "words");
        assertEquals("worse\nworst\n", updated.content());
        assertEquals("en-US", updated.languageCode());
        assertEquals(Map.of("team", "red"), updated.tags());
        assertEquals(1797328800.25, updated.lastModifiedTime());
    }

    @Test
    void listsAreFilteredWithoutCaseAndPagedByFive() {
        for (String name : List.of("b1", "B2", "b3", "b4", "b5", "b6", "other")) {
            create(VocabularyKind.VOCABULARY, name, "en-US");
        }
        PaginatedResult<VocabularyInfo> first = service.list(VocabularyKind.VOCABULARY, "READY", "B", null, null);
        assertEquals(5, first.items().size());
        assertEquals(List.of("b6"), service.list(VocabularyKind.VOCABULARY, "READY", "b", null, first.nextToken())
                .items().stream().map(VocabularyInfo::vocabularyName).toList());
        assertEquals(List.of(), names("FAILED", null));
        assertRefused("BadRequestException", () -> service.list(VocabularyKind.VOCABULARY, null, "b", null,
                first.nextToken()));
        assertRefused("BadRequestException", () -> service.list(VocabularyKind.FILTER, null, null, null, "junk"));
    }

    @Test
    void anAccountCanHaveAHundredOfEachKind() {
        for (int number = 0; number < 100; number++) {
            create(VocabularyKind.FILTER, "filter-" + number, "en-US");
        }
        assertRefused("LimitExceededException", () -> create(VocabularyKind.FILTER, "one-more", "en-US"));
        create(VocabularyKind.VOCABULARY, "one-more", "en-US");
    }

    @ParameterizedTest
    @ValueSource(strings = {"s3://terms/list.txt", "https://s3.us-east-1.amazonaws.com/terms/list.txt",
        "https://terms.s3.us-east-1.amazonaws.com/list.txt"})
    void termsAreReadFromS3(String uri) {
        object("list.txt", TABLE + "Los-Angeles\t\t\tLos Angeles\n");
        service.create(VocabularyKind.MEDICAL, "table", "en-US", new Terms(null, uri, null, null), Map.of());

        VocabularyInfo created = service.get(VocabularyKind.MEDICAL, "table");
        assertEquals("READY", created.vocabularyState());
        assertEquals(TABLE + "Los-Angeles\t\t\tLos Angeles\n", created.content());
    }

    @Test
    void theKeyOfAUrlIsDecoded() {
        object("my terms+.txt", TABLE + "CLI\t\t\t\n");
        file(VocabularyKind.MEDICAL, "https://terms.s3.us-east-1.amazonaws.com/my%20terms+.txt");
        assertEquals("READY", service.get(VocabularyKind.MEDICAL, "from-file").vocabularyState());
    }

    @Test
    void anUpdateKeepsTheLanguageAndTagsOfTheFilterItReplaces() {
        create(VocabularyKind.FILTER, "words", "en-US");
        when(s3.getObject("terms", "slow.txt")).thenAnswer(ignored -> {
            service.delete(VocabularyKind.FILTER, "words");
            service.create(VocabularyKind.FILTER, "words", "fr-FR", PHRASES, Map.of("team", "blue"));
            return new S3Object("terms", "slow.txt", "worse".getBytes(StandardCharsets.UTF_8), "text/plain");
        });
        service.update(VocabularyKind.FILTER, "words", null, new Terms(null, "s3://terms/slow.txt", null, null));

        VocabularyInfo updated = service.get(VocabularyKind.FILTER, "words");
        assertEquals("worse", updated.content());
        assertEquals("fr-FR", updated.languageCode());
        assertEquals(Map.of("team", "blue"), updated.tags());
    }

    @Test
    void aDeletedVocabularyHasNoFileToDownload() {
        create(VocabularyKind.VOCABULARY, "gone", "en-US");
        service.delete(VocabularyKind.VOCABULARY, "gone");
        assertRefused("BadRequestException", () -> service.downloadUri(VocabularyKind.VOCABULARY, "gone"));
    }

    @ParameterizedTest
    @EnumSource(VocabularyKind.class)
    void theBucketOfTheFilesHasANameS3Accepts(VocabularyKind kind) {
        assertTrue(("floci-" + DEFAULT_ACCOUNT + "-us-isof-south-1-" + kind.files()).length() <= 63);
    }

    @Test
    void aFileThatIsNotThereIsRefusedAndNothingIsStored() {
        when(s3.getObject("terms", "gone.txt")).thenThrow(new AwsException("NoSuchKey", "gone", 404));
        for (String uri : List.of("s3://terms/gone.txt", "s3://no-bucket/list.txt", "https:///list.txt", "s3:///x",
                "s3://theirs/list.txt")) {
            AwsException refused = assertRefused("BadRequestException", () -> file(VocabularyKind.MEDICAL, uri));
            assertEquals("The URI that you provided doesn't point to an S3 object. Make sure that the object exists and"
                    + " try your request again.", refused.getMessage());
        }
        assertRefused("BadRequestException", () -> file(VocabularyKind.MEDICAL, "s3://abroad/list.txt"));
        object("large.txt", "a".repeat(50 * 1024 + 1));
        assertRefused("LimitExceededException", () -> file(VocabularyKind.MEDICAL, "s3://terms/large.txt"));
        assertRefused("BadRequestException", () -> service.get(VocabularyKind.MEDICAL, "from-file"));
    }

    @Test
    void aVocabularyWhoseFileIsInvalidFailsAndAFilterIsRefused() {
        object("list.txt", "Los Angeles\n");
        file(VocabularyKind.VOCABULARY, "s3://terms/list.txt");
        VocabularyInfo failed = service.get(VocabularyKind.VOCABULARY, "from-file");
        assertEquals("FAILED", failed.vocabularyState());
        assertEquals("The entry 'Los Angeles' contains a space.", failed.failureReason());
        assertEquals(Optional.empty(), service.downloadUri(VocabularyKind.VOCABULARY, "from-file"));

        assertRefused("BadRequestException", () -> file(VocabularyKind.FILTER, "s3://terms/list.txt"));
        when(s3.getObject("terms", "latin1.txt")).thenReturn(
                new S3Object("terms", "latin1.txt", new byte[] {(byte) 0xe9}, "text/plain"));
        file(VocabularyKind.MEDICAL, "s3://terms/latin1.txt");
        assertEquals("The file is not in UTF-8.",
                service.get(VocabularyKind.MEDICAL, "from-file").failureReason());

        service.update(VocabularyKind.VOCABULARY, "from-file", "en-US", PHRASES);
        assertEquals("READY", service.get(VocabularyKind.VOCABULARY, "from-file").vocabularyState());
    }

    @Test
    void theTermsComeFromOneSource() {
        AwsException none = assertRefused("BadRequestException", () -> service.create(VocabularyKind.VOCABULARY, "v",
                "en-US", new Terms(null, null, null, null), Map.of()));
        assertEquals("Either Phrases or VocabularyFileUri field should be provided.", none.getMessage());
        assertRefused("BadRequestException", () -> service.create(VocabularyKind.FILTER, "v", "en-US",
                new Terms(List.of("a"), "s3://terms/list.txt", null, null), Map.of()));
    }

    private static VocabularyInfo legacy() {
        return new VocabularyInfo("legacy", "en-US", "READY", 1.0, null, null, null, null, null);
    }

    private void create(VocabularyKind kind, String name, String languageCode) {
        service.create(kind, name, languageCode, PHRASES, Map.of());
    }

    private void file(VocabularyKind kind, String uri) {
        service.create(kind, "from-file", "en-US", new Terms(null, uri, null, null), Map.of());
    }

    private void object(String key, String text) {
        when(s3.getObject("terms", key)).thenReturn(
                new S3Object("terms", key, text.getBytes(StandardCharsets.UTF_8), "text/plain"));
    }

    private List<String> names(String state, String contained) {
        return service.list(VocabularyKind.VOCABULARY, state, contained, null, null).items().stream()
                .map(VocabularyInfo::vocabularyName).toList();
    }

    private static AwsException assertRefused(String code, Executable request) {
        AwsException refused = assertThrows(AwsException.class, request);
        assertEquals(code, refused.getErrorCode());
        return refused;
    }
}
