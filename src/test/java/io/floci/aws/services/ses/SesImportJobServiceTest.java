package io.floci.aws.services.ses;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.aws.services.ses.model.Contact;
import io.floci.aws.services.ses.model.ImportJob;
import io.floci.aws.services.ses.model.Topic;
import io.floci.aws.services.ses.model.TopicPreference;
import io.floci.aws.testing.MutableClock;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Unit test for the import-job domain: request validation, the CSV / newline-delimited JSON record
 * formats, per-record failure counting versus whole-job failure, and the concurrency limit. The
 * worker executor runs inline so a job is terminal by the time create returns; S3 is a mock, the
 * suppression and contact services are real ones over in-memory stores so the imported rows can be
 * read back.
 */
class SesImportJobServiceTest {

    private static final String REGION = "eu-west-3";
    private static final String ACCOUNT = "000000000000";
    private static final String BUCKET = "imports";
    private static final String LIST = "newsletter";

    private S3Service s3Service;
    // What SES opens with every read allowed: the object as S3 holds it.
    private final SesImportJobService.SourceReader readable = (bucket, key, account) -> s3Service.openObject(bucket,
            key, null);
    private SesSuppressionService suppressionService;
    private SesContactService contactService;
    private InMemoryStorage<String, ImportJob> jobStore;
    private SesImportJobService service;

    @BeforeEach
    void setUp() {
        s3Service = mock(S3Service.class);
        Clock clock = Clock.fixed(Instant.parse("2026-09-18T00:00:00Z"), ZoneOffset.UTC);
        suppressionService = new SesSuppressionService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>());
        contactService = new SesContactService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                mock(SesConfigurationSetService.class), clock);
        contactService.createContactList(LIST, null,
                List.of(new Topic("Sports", "Sports", "OPT_OUT", null),
                        new Topic("Cycling", "Cycling", "OPT_IN", null)),
                null, null, REGION);
        jobStore = new InMemoryStorage<>();
        service = newService(Runnable::run);
    }

    private SesImportJobService newService(Executor workers) {
        return new SesImportJobService(jobStore, suppressionService, contactService,
                JacksonConfig.jsonMapperBuilder()
                        .findAndAddModules()
                        .build(), Clock.systemUTC(), workers, readable);
    }

    private void stubObject(String key, String content) {
        when(s3Service.openObject(BUCKET, key, null)).thenAnswer(invocation -> read(new S3Object(), content));
    }

    private static S3Service.ObjectRead read(S3Object object, String content) {
        return new S3Service.ObjectRead(object, new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8)));
    }

    private static String url(String key) {
        return "s3://" + BUCKET + "/" + key;
    }

    // ──────────────────────────── Suppression list ────────────────────────────

    @Test
    void suppressionCsvPut_addsEveryRowAndCompletes() {
        stubObject("add.csv", "alice@example.com,BOUNCE\nbob@example.com,COMPLAINT\n");

        ImportJob job = service.createSuppressionListImportJob(REGION, ACCOUNT, url("add.csv"), "CSV", "PUT");

        ImportJob stored = service.getImportJob(REGION, job.getJobId());
        assertEquals(ImportJob.STATUS_COMPLETED, stored.getJobStatus());
        assertEquals(2, stored.getProcessedRecordsCount());
        assertEquals(0, stored.getFailedRecordsCount());
        assertNotNull(stored.getCompletedTimestamp());
        assertNull(stored.getErrorMessage());
        assertEquals("BOUNCE", suppressionService.getSuppressedDestination(REGION, "alice@example.com").getReason());
        assertEquals("COMPLAINT", suppressionService.getSuppressedDestination(REGION, "bob@example.com").getReason());
    }

    @Test
    void suppressionJsonPut_countsInvalidRowsAsFailedButCompletes() {
        stubObject("add.json", """
                {"emailAddress":"alice@example.com","reason":"BOUNCE"}

                {"emailAddress":"bob@example.com","reason":"SPAM"}
                not json at all
                {"emailAddress":"carol@example.com","reason":"COMPLAINT"}
                """);

        ImportJob job = service.createSuppressionListImportJob(REGION, ACCOUNT, url("add.json"), "JSON", "PUT");

        ImportJob stored = service.getImportJob(REGION, job.getJobId());
        assertEquals(ImportJob.STATUS_COMPLETED, stored.getJobStatus());
        assertEquals(4, stored.getProcessedRecordsCount());
        assertEquals(2, stored.getFailedRecordsCount());
        assertEquals(2, suppressionService.listSuppressedDestinations(REGION, null).size());
    }

    @Test
    void suppressionCsvDelete_removesListedAddresses_missingOnesFail() {
        suppressionService.putSuppressedDestination(REGION, "alice@example.com", "BOUNCE");
        stubObject("remove.csv", "alice@example.com\nnobody@example.com\n");

        ImportJob job = service.createSuppressionListImportJob(REGION, ACCOUNT, url("remove.csv"), "CSV", "DELETE");

        ImportJob stored = service.getImportJob(REGION, job.getJobId());
        assertEquals(ImportJob.STATUS_COMPLETED, stored.getJobStatus());
        assertEquals(2, stored.getProcessedRecordsCount());
        assertEquals(1, stored.getFailedRecordsCount());
        assertTrue(suppressionService.listSuppressedDestinations(REGION, null).isEmpty());
    }

    // ──────────────────────────── Contact list ────────────────────────────

    @Test
    void contactCsvPut_readsHeaderTopicColumnsAndQuotedAttributes() {
        stubObject("contacts.csv", """
                emailAddress,unsubscribeAll,attributesData,topicPreferences.Sports,topicPreferences.Cycling
                alice@example.com,false,"{""Name"":""Alice"",""City"":""Paris""}",OPT_IN,OPT_OUT
                bob@example.com,true,,OPT_OUT,
                """);

        ImportJob job = service.createContactListImportJob(REGION, ACCOUNT, url("contacts.csv"), "CSV", LIST, "PUT");

        ImportJob stored = service.getImportJob(REGION, job.getJobId());
        assertEquals(ImportJob.STATUS_COMPLETED, stored.getJobStatus());
        assertEquals(2, stored.getProcessedRecordsCount());
        assertEquals(0, stored.getFailedRecordsCount());
        Contact alice = contactService.getContact(LIST, "alice@example.com", REGION).contact();
        assertEquals("{\"Name\":\"Alice\",\"City\":\"Paris\"}", alice.getAttributesData());
        assertEquals(Map.of("Sports", "OPT_IN", "Cycling", "OPT_OUT"), preferences(alice));
        Contact bob = contactService.getContact(LIST, "bob@example.com", REGION).contact();
        assertTrue(bob.isUnsubscribeAll());
        assertNull(bob.getAttributesData());
        assertEquals(Map.of("Sports", "OPT_OUT"), preferences(bob));
    }

    @Test
    void contactJsonPut_overridesExistingContact() {
        contactService.createContact(LIST, "alice@example.com",
                List.of(new TopicPreference("Sports", "OPT_OUT")), false, "{\"old\":true}", null, REGION);
        stubObject("contacts.json", """
                {"emailAddress":"alice@example.com","unsubscribeAll":true,"attributesData":"{\\"new\\":true}",
                 "topicPreferences":[{"topicName":"Cycling","subscriptionStatus":"OPT_IN"}]}
                """.replace("\n", ""));

        ImportJob job = service.createContactListImportJob(REGION, ACCOUNT, url("contacts.json"), "JSON", LIST, "PUT");

        ImportJob stored = service.getImportJob(REGION, job.getJobId());
        assertEquals(ImportJob.STATUS_COMPLETED, stored.getJobStatus());
        assertEquals(0, stored.getFailedRecordsCount());
        Contact alice = contactService.getContact(LIST, "alice@example.com", REGION).contact();
        assertTrue(alice.isUnsubscribeAll());
        assertEquals("{\"new\":true}", alice.getAttributesData());
        // Probed against real AWS: a PUT import replaces the contact outright, so the Sports
        // preference this record omits is cleared rather than merged.
        assertEquals(Map.of("Cycling", "OPT_IN"), preferences(alice));

        // A record carrying only the address clears the rest for the same reason.
        stubObject("bare.json", "{\"emailAddress\":\"alice@example.com\"}\n");
        service.createContactListImportJob(REGION, ACCOUNT, url("bare.json"), "JSON", LIST, "PUT");

        Contact cleared = contactService.getContact(LIST, "alice@example.com", REGION).contact();
        assertEquals(Map.of(), preferences(cleared));
        assertFalse(cleared.isUnsubscribeAll());
        assertNull(cleared.getAttributesData());
    }

    @Test
    void contactPut_keepsTheDefaultStatusOfAnExistingContactAndInheritsOnANewOne() {
        contactService.createContact(LIST, "alice@example.com", null, false, null, "OPT_OUT", REGION);
        stubObject("contacts.csv", "emailAddress\nalice@example.com\nbob@example.com\n");

        service.createContactListImportJob(REGION, ACCOUNT, url("contacts.csv"), "CSV", LIST, "PUT");

        assertEquals("OPT_OUT", contactService.getContact(LIST, "alice@example.com", REGION).contact()
                .effectiveDefaultSubscriptionStatus());
        assertEquals("INHERIT", contactService.getContact(LIST, "bob@example.com", REGION).contact()
                .effectiveDefaultSubscriptionStatus());
    }

    @Test
    void contactCsv_unknownTopicAndBadBooleanAreFailedRecords() {
        stubObject("contacts.csv", """
                emailAddress,unsubscribeAll,topicPreferences.Chess
                alice@example.com,false,OPT_IN
                bob@example.com,maybe,
                carol@example.com,,
                """);

        ImportJob job = service.createContactListImportJob(REGION, ACCOUNT, url("contacts.csv"), "CSV", LIST, "PUT");

        ImportJob stored = service.getImportJob(REGION, job.getJobId());
        assertEquals(ImportJob.STATUS_COMPLETED, stored.getJobStatus());
        assertEquals(3, stored.getProcessedRecordsCount());
        assertEquals(2, stored.getFailedRecordsCount());
        assertEquals(1, contactService.listContacts(LIST, REGION).contacts().size());
    }

    @Test
    void contactJsonDelete_removesContacts() {
        contactService.createContact(LIST, "alice@example.com", null, false, null, null, REGION);
        stubObject("remove.json", "{\"emailAddress\":\"alice@example.com\"}\n{\"emailAddress\":\"ghost@example.com\"}\n");

        ImportJob job = service.createContactListImportJob(REGION, ACCOUNT, url("remove.json"), "JSON", LIST, "DELETE");

        ImportJob stored = service.getImportJob(REGION, job.getJobId());
        assertEquals(ImportJob.STATUS_COMPLETED, stored.getJobStatus());
        assertEquals(1, stored.getFailedRecordsCount());
        assertTrue(contactService.listContacts(LIST, REGION).contacts().isEmpty());
    }

    @Test
    void contactCsv_withoutEmailAddressHeader_failsTheJob() {
        stubObject("contacts.csv", "email,unsubscribeAll\nalice@example.com,false\n");

        ImportJob job = service.createContactListImportJob(REGION, ACCOUNT, url("contacts.csv"), "CSV", LIST, "PUT");

        ImportJob stored = service.getImportJob(REGION, job.getJobId());
        assertEquals(ImportJob.STATUS_FAILED, stored.getJobStatus());
        assertTrue(stored.getErrorMessage().contains("emailAddress"));
        assertNotNull(stored.getCompletedTimestamp());
    }

    // ──────────────────────────── Whole-job failure ────────────────────────────

    @Test
    void missingObject_failsTheJobWithTheS3Message() {
        when(s3Service.openObject(eq(BUCKET), anyString(), eq(null))).thenThrow(
                new AwsException("NoSuchKey", "The specified key does not exist.", 404));

        ImportJob job = service.createSuppressionListImportJob(REGION, ACCOUNT, url("missing.csv"), "CSV", "PUT");

        ImportJob stored = service.getImportJob(REGION, job.getJobId());
        assertEquals(ImportJob.STATUS_FAILED, stored.getJobStatus());
        assertEquals("The specified key does not exist.", stored.getErrorMessage());
        assertEquals(0, stored.getProcessedRecordsCount());
    }

    /**
     * A source SES may not read, as the bucket's or the key's policy refuses it, fails the job with the AccessDenied
     * S3 answers; the read is asked for the job's own bucket, key and account.
     */
    @Test
    void sourceSesMayNotRead_failsTheJobWithS3sAccessDenied() {
        List<List<String>> asked = new ArrayList<>();
        SesImportJobService refusing = new SesImportJobService(jobStore, suppressionService,
                contactService, JacksonConfig.jsonMapperBuilder()
                .findAndAddModules()
                .build(), Clock.systemUTC(), Runnable::run, (bucket, key, account) -> {
                    asked.add(List.of(bucket, key, account));
                    throw S3Service.accessDeniedException(bucket, key);
                });

        ImportJob job = refusing.createSuppressionListImportJob(REGION, ACCOUNT, url("dir/add.csv"), "CSV", "PUT");

        ImportJob stored = refusing.getImportJob(REGION, job.getJobId());
        assertEquals(ImportJob.STATUS_FAILED, stored.getJobStatus());
        assertEquals("Access Denied", stored.getErrorMessage());
        assertEquals(List.of(List.of(BUCKET, "dir/add.csv", ACCOUNT)), asked);
    }

    /** A body whose closing {@code closed} records. */
    private static InputStream closing(AtomicBoolean closed) {
        return new ByteArrayInputStream(new byte[0]) {
            @Override
            public void close() {
                closed.set(true);
            }
        };
    }

    /** The bucket's policy decides on the version SES opened, in the bucket's partition; a refused body is closed. */
    @Test
    void sesReadsNoVersionItsBucketsPolicyRefuses() {
        SesServiceAccess access = mock(SesServiceAccess.class);
        when(s3Service.bucketPartition(BUCKET)).thenReturn("aws-cn");
        S3Object opened = new S3Object();
        AtomicBoolean closed = new AtomicBoolean();
        when(s3Service.openObject(BUCKET, "add.csv", null)).thenReturn(new S3Service.ObjectRead(opened,
                closing(closed)));
        SesImportJobService.SourceReader reader = SesImportJobService.readAsSes(s3Service, access);

        AwsException refused = assertThrows(AwsException.class, () -> reader.open(BUCKET, "add.csv", ACCOUNT));

        assertEquals("Access Denied", refused.getMessage());
        assertTrue(closed.get());
        verify(access).mayReadForImport("arn:aws-cn:s3:::imports/add.csv", opened, ACCOUNT);
        verify(access, never()).mayDecryptForImport(any(), any());
    }

    /**
     * A missing object is Access Denied to SES where the bucket's policy refuses it the read, or what tells a missing
     * object apart, as S3 answers any caller; S3's own error where it allows both.
     */
    @Test
    void aMissingObjectIsAccessDeniedUnlessTheBucketsPolicyLetsSesReadAndTellIt() {
        SesServiceAccess access = mock(SesServiceAccess.class);
        when(s3Service.bucketPartition(BUCKET)).thenReturn("aws");
        when(s3Service.openObject(BUCKET, "missing.csv", null)).thenThrow(
                new AwsException("NoSuchKey", "The specified key does not exist.", 404));
        when(s3Service.currentObjectMissing(BUCKET, "missing.csv")).thenReturn(true);
        SesImportJobService.SourceReader reader = SesImportJobService.readAsSes(s3Service, access);

        assertEquals("Access Denied", assertThrows(AwsException.class,
                () -> reader.open(BUCKET, "missing.csv", ACCOUNT)).getMessage());

        when(access.mayReadForImport("arn:aws:s3:::imports/missing.csv", null, ACCOUNT)).thenReturn(true);
        assertEquals("Access Denied", assertThrows(AwsException.class,
                () -> reader.open(BUCKET, "missing.csv", ACCOUNT)).getMessage());

        when(access.mayTellMissingForImport("arn:aws:s3:::imports", ACCOUNT)).thenReturn(true);
        assertEquals("The specified key does not exist.", assertThrows(AwsException.class,
                () -> reader.open(BUCKET, "missing.csv", ACCOUNT)).getMessage());
    }

    /** A missing bucket is S3's NoSuchBucket to SES, told before any policy is read. */
    @Test
    void aMissingBucketIsS3sNoSuchBucketWhateverSesMayRead() {
        SesServiceAccess access = mock(SesServiceAccess.class);
        AwsException noSuchBucket = new AwsException("NoSuchBucket", "The specified bucket does not exist", 404);
        when(s3Service.bucketPartition(BUCKET)).thenReturn("aws");
        when(s3Service.openObject(BUCKET, "data.csv", null)).thenThrow(noSuchBucket);
        when(s3Service.currentObjectMissing(BUCKET, "data.csv")).thenThrow(noSuchBucket);

        assertEquals("NoSuchBucket", assertThrows(AwsException.class,
                () -> SesImportJobService.readAsSes(s3Service, access).open(BUCKET, "data.csv", ACCOUNT))
                .getErrorCode());
        verifyNoInteractions(access);
    }

    /**
     * The key decided is the one the version SES opens recorded, so an object replaced after the read was asked for
     * is never read under its predecessor's key; a refused one's body is closed.
     */
    @Test
    void sesDecidesTheKeyOfTheVersionItOpens() throws Exception {
        SesServiceAccess access = mock(SesServiceAccess.class);
        when(s3Service.bucketPartition(BUCKET)).thenReturn("aws");
        S3Object opened = new S3Object();
        when(access.mayReadForImport("arn:aws:s3:::imports/add.csv", opened, ACCOUNT)).thenReturn(true);
        S3Service.NamedKmsKey key = new S3Service.NamedKmsKey("alias/imports", ACCOUNT, REGION, BUCKET, "add.csv",
                false, Map.of());
        AtomicBoolean closed = new AtomicBoolean();
        when(s3Service.openObject(BUCKET, "add.csv", null)).thenReturn(new S3Service.ObjectRead(opened,
                closing(closed)));
        when(s3Service.objectKmsKey(opened)).thenReturn(key);
        SesImportJobService.SourceReader reader = SesImportJobService.readAsSes(s3Service, access);

        AwsException refused = assertThrows(AwsException.class, () -> reader.open(BUCKET, "add.csv", ACCOUNT));
        assertEquals("Access Denied", refused.getMessage());
        assertTrue(closed.get());

        when(access.mayDecryptForImport(key, ACCOUNT)).thenReturn(true);
        assertEquals(opened, reader.open(BUCKET, "add.csv", ACCOUNT).object());
        verify(s3Service, never()).objectKmsKey(anyString(), anyString(), any());
    }

    /** An object under no KMS key needs only its bucket's policy. */
    @Test
    void sesReadsAnObjectUnderNoKeyAsItsBucketsPolicyAllows() throws Exception {
        SesServiceAccess access = mock(SesServiceAccess.class);
        when(s3Service.bucketPartition(BUCKET)).thenReturn("aws");
        when(access.mayReadForImport(eq("arn:aws:s3:::imports/add.csv"), any(), eq(ACCOUNT))).thenReturn(true);
        stubObject("add.csv", "alice@example.com,BOUNCE\n");

        try (S3Service.ObjectRead read = SesImportJobService.readAsSes(s3Service, access)
                .open(BUCKET, "add.csv", ACCOUNT)) {
            assertEquals("alice@example.com,BOUNCE\n", new String(read.body().readAllBytes(), StandardCharsets.UTF_8));
        }
        verify(access, never()).mayDecryptForImport(any(), any());
    }

    @Test
    void contactListDeletedBeforeTheWorkerRuns_failsTheJob() {
        stubObject("contacts.csv", "emailAddress\nalice@example.com\n");
        // Hold the worker so the list can be deleted between create and run.
        List<Runnable> queued = new ArrayList<>();
        SesImportJobService deferred = newService(queued::add);

        ImportJob job = deferred.createContactListImportJob(REGION, ACCOUNT, url("contacts.csv"), "CSV", LIST, "PUT");
        assertEquals(ImportJob.STATUS_CREATED, deferred.getImportJob(REGION, job.getJobId()).getJobStatus());
        contactService.deleteContactList(LIST, REGION);
        queued.forEach(Runnable::run);

        ImportJob stored = deferred.getImportJob(REGION, job.getJobId());
        assertEquals(ImportJob.STATUS_FAILED, stored.getJobStatus());
        assertNotNull(stored.getErrorMessage());
    }

    // ──────────────────────────── Validation ────────────────────────────

    @Test
    void create_rejectsBadUrlFormatAndAction() {
        assertBadRequest(() -> service.createSuppressionListImportJob(REGION, ACCOUNT, "https://x/y", "CSV", "PUT"));
        assertBadRequest(() -> service.createSuppressionListImportJob(REGION, ACCOUNT, "s3://bucket", "CSV", "PUT"));
        assertBadRequest(() -> service.createSuppressionListImportJob(REGION, ACCOUNT, url("a.csv"), "XML", "PUT"));
        assertBadRequest(() -> service.createSuppressionListImportJob(REGION, ACCOUNT, url("a.csv"), "CSV", "UPSERT"));
        assertTrue(service.listImportJobs(REGION, null).isEmpty());
    }

    @Test
    void create_unknownContactList_isNotFound() {
        AwsException e = assertThrows(AwsException.class,
                () -> service.createContactListImportJob(REGION, ACCOUNT, url("a.csv"), "CSV", "missing", "PUT"));
        assertEquals("NotFoundException", e.getErrorCode());
        // Probed against real AWS: this path words it differently from the contact-list APIs.
        assertEquals("ContactList <missing> doesn't exist", e.getMessage());
        assertTrue(service.listImportJobs(REGION, null).isEmpty());
    }

    @Test
    void create_rejectsMoreThanTwentyInProgressJobs() {
        stubObject("a.csv", "alice@example.com,BOUNCE\n");
        SesImportJobService parked = newService(task -> { });
        for (int i = 0; i < SesImportJobService.MAX_CONCURRENT_JOBS; i++) {
            parked.createSuppressionListImportJob(REGION, ACCOUNT, url("a.csv"), "CSV", "PUT");
        }

        AwsException e = assertThrows(AwsException.class,
                () -> parked.createSuppressionListImportJob(REGION, ACCOUNT, url("a.csv"), "CSV", "PUT"));
        assertEquals("LimitExceededException", e.getErrorCode());
        // Jobs in another region do not count against this region's limit.
        assertEquals(ImportJob.STATUS_CREATED,
                parked.createSuppressionListImportJob("us-east-1", ACCOUNT, url("a.csv"), "CSV", "PUT").getJobStatus());
    }

    @Test
    void getImportJob_unknownId_isNotFound() {
        AwsException e = assertThrows(AwsException.class, () -> service.getImportJob(REGION, "nope"));
        assertEquals("NotFoundException", e.getErrorCode());
        assertEquals(404, e.getHttpStatus());
    }

    @Test
    void listImportJobs_filtersByDestinationTypeAndRejectsBadPaging() {
        stubObject("a.csv", "alice@example.com,BOUNCE\n");
        stubObject("c.csv", "emailAddress\ncarol@example.com\n");
        service.createSuppressionListImportJob(REGION, ACCOUNT, url("a.csv"), "CSV", "PUT");
        service.createContactListImportJob(REGION, ACCOUNT, url("c.csv"), "CSV", LIST, "PUT");

        assertEquals(2, service.listImportJobs(REGION, null).size());
        assertEquals(1, service.listImportJobs(REGION, "CONTACT_LIST", SesListPaging.V2_LIST_IMPORT_JOBS, 10, null)
                .items().size());
        assertEquals(1, service.listImportJobs(REGION, "SUPPRESSION_LIST").size());
        assertTrue(service.listImportJobs("us-east-1", null).isEmpty());
        assertBadRequest(() -> service.listImportJobs(REGION, "EXPORT"));
        assertBadRequest(() -> service.listImportJobs(REGION, null, SesListPaging.V2_LIST_IMPORT_JOBS, 0, null));
        assertBadRequest(() -> service.listImportJobs(REGION, null, SesListPaging.V2_LIST_IMPORT_JOBS, null, "token"));
    }

    @Test
    void listImportJobs_oldestFirst_andPagesOnThatOrder() {
        stubObject("a.csv", "alice@example.com,BOUNCE\n");
        // A ticking clock separates the creation stamps, so creation order can beat job-id order.
        SesImportJobService ticking = new SesImportJobService(jobStore, suppressionService,
                contactService, JacksonConfig.jsonMapperBuilder()
                .findAndAddModules()
                .build(), new MutableClock(), Runnable::run, readable);
        List<String> created = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            created.add(ticking.createSuppressionListImportJob(REGION, ACCOUNT, url("a.csv"), "CSV", "PUT").getJobId());
        }

        assertEquals(created, ticking.listImportJobs(REGION, null).stream().map(ImportJob::getJobId).toList());

        PaginatedResult<ImportJob> first = ticking.listImportJobs(REGION, null,
                SesListPaging.V2_LIST_IMPORT_JOBS, 2, null);
        assertEquals(created.subList(0, 2), first.items().stream().map(ImportJob::getJobId).toList());
        assertNotNull(first.nextToken());
        PaginatedResult<ImportJob> rest = ticking.listImportJobs(REGION, null,
                SesListPaging.V2_LIST_IMPORT_JOBS, 10, first.nextToken());
        assertEquals(created.subList(2, 5), rest.items().stream().map(ImportJob::getJobId).toList());
        assertNull(rest.nextToken());
    }

    @Test
    void jsonLine_withTrailingTokensOrWrongMemberTypes_isAFailedRecord() {
        stubObject("contacts.json", """
                {"emailAddress":"alice@example.com"} garbage
                {"emailAddress":"bob@example.com","attributesData":123}
                {"emailAddress":"carol@example.com","topicPreferences":[{"topicName":"Sports","subscriptionStatus":true}]}
                {"emailAddress":"dave@example.com","topicPreferences":["Sports"]}
                {"emailAddress":"erin@example.com"}
                """);

        ImportJob job = service.createContactListImportJob(REGION, ACCOUNT, url("contacts.json"), "JSON", LIST, "PUT");

        ImportJob stored = service.getImportJob(REGION, job.getJobId());
        assertEquals(ImportJob.STATUS_COMPLETED, stored.getJobStatus());
        assertEquals(5, stored.getProcessedRecordsCount());
        assertEquals(4, stored.getFailedRecordsCount());
        assertEquals(1, contactService.listContacts(LIST, REGION).contacts().size());
    }

    @Test
    void contactRecords_thatDoNotFitTheAttributesSchema_areFailedRecords() {
        contactService.createContact(LIST, "alice@example.com", null, null, "{\"plan\":\"old\"}", null, REGION);
        contactService.updateContactList(LIST, null, null, Map.of("plan", "STRING"), REGION);
        stubObject("contacts.json", """
                {"emailAddress":"alice@example.com","attributesData":"{\\"plan\\":1}"}
                {"emailAddress":"bob@example.com","attributesData":"{\\"other\\":\\"x\\"}"}
                {"emailAddress":"carol@example.com","attributesData":"{\\"plan\\":\\"new\\"}"}
                """);

        ImportJob job = service.createContactListImportJob(REGION, ACCOUNT, url("contacts.json"), "JSON", LIST, "PUT");

        ImportJob stored = service.getImportJob(REGION, job.getJobId());
        assertEquals(ImportJob.STATUS_COMPLETED, stored.getJobStatus());
        assertEquals(2, stored.getFailedRecordsCount());
        assertEquals(List.of("{\"plan\":\"old\"}", "{\"plan\":\"new\"}"),
                contactService.listContacts(LIST, REGION).contacts().stream().map(Contact::getAttributesData).toList());
    }

    @Test
    void contactCsv_quotedFieldMayContainLineBreaks() {
        stubObject("contacts.csv", "emailAddress,attributesData\r\n"
                + "alice@example.com,\"{\r\n  \"\"Name\"\": \"\"Alice\"\"\r\n}\"\r\n"
                + "bob@example.com,\r\n");

        ImportJob job = service.createContactListImportJob(REGION, ACCOUNT, url("contacts.csv"), "CSV", LIST, "PUT");

        ImportJob stored = service.getImportJob(REGION, job.getJobId());
        assertEquals(ImportJob.STATUS_COMPLETED, stored.getJobStatus());
        assertEquals(2, stored.getProcessedRecordsCount());
        assertEquals(0, stored.getFailedRecordsCount());
        assertEquals("{\r\n  \"Name\": \"Alice\"\r\n}",
                contactService.getContact(LIST, "alice@example.com", REGION).contact().getAttributesData());
    }

    @Test
    void create_isSerializedAgainstTheConcurrencyLimit() throws InterruptedException {
        stubObject("a.csv", "alice@example.com,BOUNCE\n");
        SesImportJobService parked = newService(task -> { });
        int attempts = SesImportJobService.MAX_CONCURRENT_JOBS * 2;
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger rejected = new AtomicInteger();
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < attempts; i++) {
            Thread t = new Thread(() -> {
                try {
                    start.await();
                    parked.createSuppressionListImportJob(REGION, ACCOUNT, url("a.csv"), "CSV", "PUT");
                } catch (AwsException e) {
                    rejected.incrementAndGet();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            threads.add(t);
            t.start();
        }
        start.countDown();
        for (Thread t : threads) {
            t.join();
        }

        assertEquals(SesImportJobService.MAX_CONCURRENT_JOBS, rejected.get());
        assertEquals(SesImportJobService.MAX_CONCURRENT_JOBS, parked.listImportJobs(REGION, null).size());
    }

    @Test
    void beforeReset_stopsAQueuedWorkerBeforeItWrites() {
        stubObject("a.csv", "alice@example.com,BOUNCE\n");
        List<Runnable> queued = new ArrayList<>();
        SesImportJobService deferred = newService(queued::add);
        ImportJob job = deferred.createSuppressionListImportJob(REGION, ACCOUNT, url("a.csv"), "CSV", "PUT");

        deferred.beforeReset();
        queued.forEach(Runnable::run);
        deferred.afterReset();

        assertEquals(ImportJob.STATUS_CREATED, deferred.getImportJob(REGION, job.getJobId()).getJobStatus());
        assertTrue(suppressionService.listSuppressedDestinations(REGION, null).isEmpty());
    }

    @Test
    void beforeReset_waitsForARunningWorkerAndBlocksCreatesUntilAfterReset() throws Exception {
        CountDownLatch s3Blocked = new CountDownLatch(1);
        CountDownLatch releaseS3 = new CountDownLatch(1);
        when(s3Service.openObject(BUCKET, "slow.csv", null)).thenAnswer(invocation -> {
            s3Blocked.countDown();
            releaseS3.await();
            return read(new S3Object(), "alice@example.com,BOUNCE\n");
        });
        stubObject("a.csv", "bob@example.com,BOUNCE\n");
        SesImportJobService threaded = newService(task -> new Thread(task).start());
        ImportJob slow = threaded.createSuppressionListImportJob(REGION, ACCOUNT, url("slow.csv"), "CSV", "PUT");
        assertTrue(s3Blocked.await(5, TimeUnit.SECONDS));

        Thread reset = new Thread(threaded::beforeReset);
        reset.start();
        reset.join(300);
        assertTrue(reset.isAlive(), "beforeReset must wait for the running worker");
        // The create has to race the drain, not follow it: a job admitted between beforeReset and
        // the storage wipe is exactly what the admission gate exists to stop.
        AtomicInteger created = new AtomicInteger();
        Thread create = new Thread(() -> {
            threaded.createSuppressionListImportJob(REGION, ACCOUNT, url("a.csv"), "CSV", "PUT");
            created.incrementAndGet();
        });
        create.start();
        create.join(300);
        assertEquals(0, created.get(), "a create arriving while the drain runs waits");

        releaseS3.countDown();
        reset.join(5_000);
        assertFalse(reset.isAlive(), "beforeReset returns once the worker has left");
        create.join(300);
        assertEquals(0, created.get(), "and keeps waiting until the reset finishes");

        threaded.afterReset();
        create.join(5_000);
        assertEquals(1, created.get());
        // The slow worker was abandoned: no write after the reset started.
        assertEquals(ImportJob.STATUS_PROCESSING, threaded.getImportJob(REGION, slow.getJobId()).getJobStatus());
        assertTrue(suppressionService.findSuppressedDestination(REGION, "alice@example.com").isEmpty());
    }

    @Test
    void beforeReset_givesUpOnAWedgedWorkerInsteadOfHangingTheReset() throws Exception {
        CountDownLatch blocked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(s3Service.openObject(BUCKET, "wedged.csv", null)).thenAnswer(invocation -> {
            blocked.countDown();
            release.await();
            return read(new S3Object(), "alice@example.com,BOUNCE\n");
        });
        SesImportJobService threaded = new SesImportJobService(jobStore, suppressionService,
                contactService, JacksonConfig.jsonMapperBuilder()
                .findAndAddModules()
                .build(), Clock.systemUTC(),
                task -> new Thread(task).start(), readable, 200);
        threaded.createSuppressionListImportJob(REGION, ACCOUNT, url("wedged.csv"), "CSV", "PUT");
        assertTrue(blocked.await(5, TimeUnit.SECONDS));

        // The worker never finishes, so the drain has to time out rather than block the reset.
        long started = System.currentTimeMillis();
        threaded.beforeReset();
        long waited = System.currentTimeMillis() - started;

        assertTrue(waited >= 200, "the drain should wait for its deadline, waited " + waited + "ms");
        assertTrue(waited < 5_000, "beforeReset must return on the deadline, waited " + waited + "ms");
        release.countDown();
        threaded.afterReset();
    }

    @Test
    void storedJobIsASnapshot_soAnEarlierPollIsNeverMutatedUnderTheReader() throws Exception {
        CountDownLatch blocked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(s3Service.openObject(BUCKET, "slow.csv", null)).thenAnswer(invocation -> {
            blocked.countDown();
            release.await();
            return read(new S3Object(), "alice@example.com,BOUNCE\n");
        });
        SesImportJobService threaded = newService(task -> new Thread(task).start());
        ImportJob job = threaded.createSuppressionListImportJob(REGION, ACCOUNT, url("slow.csv"), "CSV", "PUT");
        assertTrue(blocked.await(5, TimeUnit.SECONDS));

        ImportJob midRun = threaded.getImportJob(REGION, job.getJobId());
        assertEquals(ImportJob.STATUS_PROCESSING, midRun.getJobStatus());
        release.countDown();
        ImportJob finished = awaitTerminal(threaded, job.getJobId());

        assertEquals(ImportJob.STATUS_COMPLETED, finished.getJobStatus());
        assertNotNull(finished.getCompletedTimestamp());
        assertEquals(1, finished.getProcessedRecordsCount());
        // The worker keeps mutating its own copy, so the record the earlier poll returned is frozen:
        // a poll can never catch a transition half applied (COMPLETED with no CompletedTimestamp).
        assertEquals(ImportJob.STATUS_PROCESSING, midRun.getJobStatus());
        assertEquals(0, midRun.getProcessedRecordsCount());
        assertNull(midRun.getCompletedTimestamp());
    }

    private static ImportJob awaitTerminal(SesImportJobService service, String jobId) throws InterruptedException {
        for (int i = 0; i < 250; i++) {
            ImportJob job = service.getImportJob(REGION, jobId);
            if (job.isTerminal()) {
                return job;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("import job " + jobId + " never reached a terminal status");
    }

    @Test
    void longImportRepublishesItsCountersAsItRuns() {
        int records = SesImportJobService.PROGRESS_RECORD_INTERVAL * 2 + 5;
        StringBuilder csv = new StringBuilder();
        for (int i = 0; i < records; i++) {
            csv.append("user").append(i).append("@example.com,BOUNCE\n");
        }
        stubObject("bulk.csv", csv.toString());
        List<Long> publishedCounts = new ArrayList<>();
        StorageBackend<String, ImportJob> recording = new InMemoryStorage<>() {
            @Override
            public void put(String key, ImportJob value) {
                publishedCounts.add(value.getProcessedRecordsCount());
                super.put(key, value);
            }
        };
        SesImportJobService service = new SesImportJobService(recording, suppressionService,
                contactService, JacksonConfig.jsonMapperBuilder()
                .findAndAddModules()
                .build(), Clock.systemUTC(), Runnable::run, readable);

        ImportJob job = service.createSuppressionListImportJob(REGION, ACCOUNT, url("bulk.csv"), "CSV", "PUT");

        assertEquals(records, service.getImportJob(REGION, job.getJobId()).getProcessedRecordsCount());
        // A poll partway through sees real progress rather than 0 until the job ends.
        assertEquals(List.of(0L, 0L, 100L, 200L, (long) records), publishedCounts);
    }

    @Test
    void suppressionCsv_wrongColumnCountIsAFailedRecord() {
        stubObject("mixed.csv", "alice@example.com,BOUNCE,extra\nbob@example.com\ncarol@example.com,COMPLAINT\n");

        ImportJob job = service.createSuppressionListImportJob(REGION, ACCOUNT, url("mixed.csv"), "CSV", "PUT");

        ImportJob stored = service.getImportJob(REGION, job.getJobId());
        assertEquals(3, stored.getProcessedRecordsCount());
        assertEquals(2, stored.getFailedRecordsCount());
        assertEquals(1, suppressionService.listSuppressedDestinations(REGION, null).size());
    }

    @Test
    void csv_unterminatedQuote_failsTheJob() {
        stubObject("broken.csv", "emailAddress,attributesData\nalice@example.com,\"{unterminated\n");

        ImportJob job = service.createContactListImportJob(REGION, ACCOUNT, url("broken.csv"), "CSV", LIST, "PUT");

        ImportJob stored = service.getImportJob(REGION, job.getJobId());
        assertEquals(ImportJob.STATUS_FAILED, stored.getJobStatus());
        assertTrue(stored.getErrorMessage().contains("unterminated"));
        assertTrue(contactService.listContacts(LIST, REGION).contacts().isEmpty());
    }

    @Test
    void contactListDeletedDuringTheRun_failsTheJob() {
        stubObject("contacts.csv", "emailAddress\nalice@example.com\nbob@example.com\n");
        SesContactService deletingService = mock(SesContactService.class);
        when(deletingService.getContactList(LIST, REGION)).thenReturn(contactService.getContactList(LIST, REGION));
        when(deletingService.createContact(eq(LIST), anyString(), any(),
                any(), any(), any(), eq(REGION)))
                .thenAnswer(invocation -> {
                    when(deletingService.getContactList(LIST, REGION))
                            .thenThrow(new AwsException("NotFoundException", "List " + LIST + " not found.", 404));
                    throw new AwsException("NotFoundException", "List " + LIST + " not found.", 404);
                });
        SesImportJobService racing = new SesImportJobService(jobStore, suppressionService,
                deletingService, JacksonConfig.jsonMapperBuilder()
                .findAndAddModules()
                .build(), Clock.systemUTC(), Runnable::run, readable);

        ImportJob job = racing.createContactListImportJob(REGION, ACCOUNT, url("contacts.csv"), "CSV", LIST, "PUT");

        ImportJob stored = racing.getImportJob(REGION, job.getJobId());
        assertEquals(ImportJob.STATUS_FAILED, stored.getJobStatus());
        assertEquals("ContactList <" + LIST + "> doesn't exist", stored.getErrorMessage());
        assertEquals(1, stored.getProcessedRecordsCount());
    }

    @Test
    void contactCsv_wrongRowWidthOrBadQuotingIsAFailedRecord() {
        stubObject("contacts.csv", """
                emailAddress,attributesData
                alice@example.com,"{}",extra
                bob@example.com,"x"junk
                carol@example.com,ab"c
                dave@example.com,
                """);

        ImportJob job = service.createContactListImportJob(REGION, ACCOUNT, url("contacts.csv"), "CSV", LIST, "PUT");

        ImportJob stored = service.getImportJob(REGION, job.getJobId());
        assertEquals(ImportJob.STATUS_COMPLETED, stored.getJobStatus());
        assertEquals(4, stored.getProcessedRecordsCount());
        // The wrong-width row and the one with data after a closing quote fail; carol's bare quote
        // is data, as the developer guide's own unquoted attributesData shows.
        assertEquals(2, stored.getFailedRecordsCount());
        assertEquals(2, contactService.listContacts(LIST, REGION).contacts().size());
    }

    @Test
    void recoverInterruptedJobs_failsNonTerminalJobsLeftInAnAccountAwareStore() {
        AccountAwareStorageBackend<ImportJob> persisted =
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null, ACCOUNT);
        ImportJob stuck = new ImportJob();
        stuck.setJobId("stuck");
        stuck.setRegion(REGION);
        stuck.setDestinationType(ImportJob.DESTINATION_SUPPRESSION_LIST);
        stuck.setImportAction("PUT");
        stuck.setJobStatus(ImportJob.STATUS_PROCESSING);
        stuck.setCreatedTimestamp(Instant.now());
        persisted.putForAccount(ACCOUNT, SesImportJobService.key(REGION, "stuck"), stuck);
        ImportJob done = new ImportJob();
        done.setJobId("done");
        done.setRegion(REGION);
        done.setDestinationType(ImportJob.DESTINATION_SUPPRESSION_LIST);
        done.setImportAction("PUT");
        done.setJobStatus(ImportJob.STATUS_COMPLETED);
        done.setCreatedTimestamp(Instant.now());
        persisted.putForAccount(ACCOUNT, SesImportJobService.key(REGION, "done"), done);

        SesImportJobService restarted = new SesImportJobService(persisted, suppressionService,
                contactService, JacksonConfig.jsonMapperBuilder()
                .findAndAddModules()
                .build(), Clock.systemUTC(), Runnable::run, readable);

        ImportJob recovered = restarted.getImportJob(REGION, "stuck");
        assertEquals(ImportJob.STATUS_FAILED, recovered.getJobStatus());
        assertEquals(SesImportJobService.RESTART_FAILURE_MESSAGE, recovered.getErrorMessage());
        assertNotNull(recovered.getCompletedTimestamp());
        assertEquals(ImportJob.STATUS_COMPLETED, restarted.getImportJob(REGION, "done").getJobStatus());
    }

    private static void assertBadRequest(Runnable call) {
        AwsException e = assertThrows(AwsException.class, call::run);
        assertEquals("BadRequestException", e.getErrorCode());
    }

    private static Map<String, String> preferences(Contact contact) {
        return contact.getTopicPreferences().stream()
                .collect(Collectors.toMap(TopicPreference::getTopicName, TopicPreference::getSubscriptionStatus));
    }
}
