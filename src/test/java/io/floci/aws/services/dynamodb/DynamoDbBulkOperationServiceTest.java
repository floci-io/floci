package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.dynamodb.model.BulkOperationDescription;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.aws.testing.MutableClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DynamoDbBulkOperationServiceTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final MutableClock clock = new MutableClock();
    private DynamoDbBulkOperationService service;

    @BeforeEach
    void setUp() {
        DynamoDbService tables = mock(DynamoDbService.class);
        when(tables.describeTable(anyString(), anyString())).thenAnswer(call -> {
            TableDefinition table = new TableDefinition();
            table.setTableName(call.getArgument(0));
            table.setTableId("id-" + call.getArgument(0));
            table.setTableStatus("ACTIVE");
            return table;
        });
        DynamoDbCallerAccess callerAccess = mock(DynamoDbCallerAccess.class);
        when(callerAccess.currentCaller()).thenReturn(DynamoDbCallerAccess.Caller.UNCHECKED);
        service = new DynamoDbBulkOperationService(tables, mock(S3Service.class), callerAccess,
                new RegionResolver(REGION, ACCOUNT), MAPPER, AccountAwareStorageBackend.inMemory(ACCOUNT), clock);
        // The workers never run: these tests are about the operations' records, not their loads.
        service.useWorkers(work -> { });
    }

    @Test
    void listReturnsTheMostRecentFirstInPages() {
        List<String> started = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            started.add(service.start(startRequest("Ordered" + i), REGION, record -> { }).getBulkOperationArn());
            clock.advance(Duration.ofMillis(1));
        }

        DynamoDbBulkOperationService.ListResult first = service.list(MAPPER.readTree("{\"MaxResults\": 2}"), REGION);
        assertEquals(List.of(started.get(2), started.get(1)), arns(first.operations()));
        assertNotNull(first.nextToken());

        DynamoDbBulkOperationService.ListResult rest = service.list(
                MAPPER.readTree("{\"NextToken\": \"" + first.nextToken() + "\"}"), REGION);
        assertEquals(List.of(started.get(0)), arns(rest.operations()));
        assertNull(rest.nextToken());
    }

    /**
     * "DynamoDB checks the caller's permissions again while the operation runs": a caller that has lost
     * dynamodb:BulkPutItems after the first of two input objects has the operation fail before the second is read,
     * the first object's item staying in the table.
     */
    @Test
    void aCallerLosingBulkPutItemsBetweenTwoObjectsFailsTheOperationBeforeTheSecond() {
        LoadingTable loading = new LoadingTable(losingAt(2, () -> { }));
        String arn = loading.service.start(startRequest("Loading"), REGION, record -> { }).getBulkOperationArn();
        loading.runWorkers();

        BulkOperationDescription done = describe(loading.service, arn);
        assertEquals("FAILED", done.getBulkOperationStatus());
        assertEquals("DynamoDBAccessDeniedException", done.getFailureCode());
        assertEquals("no dynamodb:BulkPutItems", done.getFailureMessage());
        assertEquals(1, done.getProcessedItemCount());
        verify(loading.tables, times(1)).bulkPutItem(eq("Loading"), any(), isNull(), isNull(), isNull(), eq(REGION),
                eq("ALL_OLD"));
        verify(loading.s3, never()).openObject("in", "part-b.json", null);
    }

    @ParameterizedTest
    @CsvSource({"20000, FAILED", "0, COMPLETED_WITH_ERRORS"})
    void anObjectOverwrittenAfterTheListingIsJudgedByTheSizeThatWasRead(int padding, String status) {
        LoadingTable loading = new LoadingTable(DynamoDbCallerAccess.Caller.UNCHECKED);
        loading.store("part-b.json", "x\n" + " ".repeat(padding));
        String arn = loading.service.start(startRequest("Loading"), REGION, record -> { }).getBulkOperationArn();
        loading.runWorkers();

        assertEquals(status, describe(loading.service, arn).getBulkOperationStatus());
    }

    /** A cancel accepted while the caller is checked again ends the operation CANCELLED, not FAILED. */
    @Test
    void aCancelAcceptedWhileTheCallerIsCheckedAgainEndsTheOperationCancelled() {
        AtomicReference<String> started = new AtomicReference<>();
        AtomicReference<LoadingTable> table = new AtomicReference<>();
        table.set(new LoadingTable(losingAt(1, () -> table.get().service.cancel(
                MAPPER.readTree("{\"BulkOperationArn\": \"" + started.get() + "\"}"), REGION))));
        started.set(table.get().service.start(startRequest("Loading"), REGION, record -> { }).getBulkOperationArn());
        table.get().runWorkers();

        BulkOperationDescription done = describe(table.get().service, started.get());
        assertEquals("CANCELLED", done.getBulkOperationStatus());
        assertEquals("RequestCancelled", done.getFailureCode());
        verify(table.get().tables, never()).bulkPutItem(any(), any(), any(), any(), any(), any(), any());
    }

    /**
     * The running page's table of failure codes gives "an AWS KMS key for the table or the Amazon S3 objects" one row:
     * a caller S3 may not ask AWS KMS for kms:Decrypt on an input object's key as has the operation fail with the code
     * of a lost table key, where the object is not reported and skipped, and nothing is written.
     */
    @Test
    void aKeyRequestRefusedForAnInputObjectFailsTheOperationWithTheCodeOfALostTableKey() {
        LoadingTable loading = new LoadingTable(refusingKey("kms:Decrypt"));
        when(loading.s3.objectKmsKey(any(S3Object.class))).thenReturn(OBJECT_KEY);
        String arn = loading.service.start(startRequest("Loading"), REGION, record -> { }).getBulkOperationArn();
        loading.runWorkers();

        BulkOperationDescription done = describe(loading.service, arn);
        assertEquals("FAILED", done.getBulkOperationStatus());
        assertEquals("KmsAccessDeniedException", done.getFailureCode());
        assertEquals("no kms:Decrypt", done.getFailureMessage());
        assertEquals(0, done.getProcessedItemCount());
        verify(loading.tables, never()).bulkPutItem(any(), any(), any(), any(), any(), any(), any());
    }

    /**
     * A caller S3 may not ask for kms:GenerateDataKey on the key a report is written under has the operation fail with
     * the code of a lost table key once its items are written, its message starting "Manifest is not available."
     */
    @Test
    void aKeyRequestRefusedForAReportFailsTheOperationWithTheCodeOfALostTableKeyOnceItsItemsAreWritten() {
        LoadingTable loading = new LoadingTable(refusingKey("kms:GenerateDataKey"));
        when(loading.s3.creationKmsKey(any(), any(), any(), any(), anyBoolean(), any(), any())).thenReturn(OBJECT_KEY);
        String arn = loading.service.start(startRequest("Loading"), REGION, record -> { }).getBulkOperationArn();
        loading.runWorkers();

        BulkOperationDescription done = describe(loading.service, arn);
        assertEquals("FAILED", done.getBulkOperationStatus());
        assertEquals("KmsAccessDeniedException", done.getFailureCode());
        assertEquals("Manifest is not available. no kms:GenerateDataKey", done.getFailureMessage());
        assertEquals(2, done.getProcessedItemCount());
        verify(loading.s3, never()).putObject(any(), any(), any(byte[].class), any(), any(), any());
    }

    /** A KMS key an object is read or written under, as S3 names it. */
    private static final S3Service.NamedKmsKey OBJECT_KEY = new S3Service.NamedKmsKey(
            "arn:aws:kms:" + REGION + ":" + ACCOUNT + ":key/object-key", ACCOUNT, REGION, "in", "part-a.json", false,
            null);

    /** A caller allowed everything but the requests S3 makes to AWS KMS for {@code action}. */
    private static DynamoDbCallerAccess.Caller refusingKey(String action) {
        return new DynamoDbCallerAccess.Caller((via, requested, resource) -> Optional.empty(),
                (via, use, name, account, region, request) -> use.action().equals(action)
                        ? Optional.of("no " + action) : Optional.empty(),
                (context, key) -> null, IamEnforcementFilter.OperationRecheck.UNCHECKED);
    }

    /**
     * A re-check that allows the caller until the {@code call}-th time it is asked for dynamodb:BulkPutItems, which
     * runs {@code meanwhile} and refuses it; the key the table holds is allowed each time.
     */
    private static IamEnforcementFilter.OperationRecheck losingAt(int call, Runnable meanwhile) {
        AtomicInteger asked = new AtomicInteger();
        return new IamEnforcementFilter.OperationRecheck() {
            @Override
            public Optional<String> action(String action, String resource) {
                if (asked.incrementAndGet() < call) {
                    return Optional.empty();
                }
                meanwhile.run();
                return Optional.of("no " + action);
            }

            @Override
            public Optional<String> held(IamAuthorizedActions.HeldUse held, String resource) {
                return Optional.empty();
            }
        };
    }

    private static BulkOperationDescription describe(DynamoDbBulkOperationService service, String arn) {
        return service.describe(MAPPER.readTree("{\"BulkOperationArn\": \"" + arn + "\"}"), REGION);
    }

    /**
     * A bulk operation service whose workers wait until {@link #runWorkers}, writing to a table and reading its input
     * from a bucket holding two objects of one record each, as {@code caller}, or as a caller allowed everything but
     * what {@code recheck} refuses.
     */
    private final class LoadingTable {

        private final DynamoDbService tables = mock(DynamoDbService.class);
        private final S3Service s3 = mock(S3Service.class);
        private final List<Runnable> held = new ArrayList<>();
        private final DynamoDbBulkOperationService service;

        LoadingTable(IamEnforcementFilter.OperationRecheck recheck) {
            this(new DynamoDbCallerAccess.Caller((via, action, resource) -> Optional.empty(),
                    IamEnforcementFilter.ForwardedRequestCheck.UNCHECKED, (context, key) -> null, recheck));
        }

        LoadingTable(DynamoDbCallerAccess.Caller caller) {
            TableDefinition table = new TableDefinition();
            table.setTableName("Loading");
            table.setTableId("id-Loading");
            table.setTableArn("arn:aws:dynamodb:" + REGION + ":" + ACCOUNT + ":table/Loading");
            table.setTableStatus("ACTIVE");
            when(tables.describeTable("Loading", REGION)).thenReturn(table);
            when(tables.tableControlLock("Loading", REGION)).thenReturn(new Object());
            when(tables.findTableForItemCall("Loading", REGION)).thenReturn(Optional.of(table));
            when(s3.getBucketOwnerAccountId(anyString())).thenReturn(ACCOUNT);
            List<S3Object> objects = new ArrayList<>();
            for (String pk : List.of("a", "b")) {
                objects.add(store("part-" + pk + ".json", "{\"Item\":{\"pk\":{\"S\":\"" + pk + "\"}}}\n"));
            }
            when(s3.listObjects("in", "", null, Integer.MAX_VALUE)).thenReturn(List.copyOf(objects));
            DynamoDbCallerAccess callerAccess = mock(DynamoDbCallerAccess.class);
            when(callerAccess.currentCaller()).thenReturn(caller);
            service = new DynamoDbBulkOperationService(tables, s3, callerAccess, new RegionResolver(REGION, ACCOUNT),
                    MAPPER, AccountAwareStorageBackend.inMemory(ACCOUNT), clock);
            service.useWorkers(held::add);
        }

        S3Object store(String key, String body) {
            S3Object object = new S3Object();
            object.setKey(key);
            object.setETag("\"etag-" + key + "\"");
            object.setSize(body.length());
            when(s3.openObject("in", key, null)).thenAnswer(call -> new S3Service.ObjectRead(object,
                    new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8))));
            return object;
        }

        void runWorkers() {
            List<Runnable> waiting = List.copyOf(held);
            held.clear();
            waiting.forEach(Runnable::run);
        }
    }

    private static List<String> arns(List<BulkOperationDescription> operations) {
        return operations.stream().map(BulkOperationDescription::getBulkOperationArn).toList();
    }

    private static JsonNode startRequest(String table) {
        return MAPPER.readTree("""
                {
                    "TableName": "%s",
                    "InputS3Configuration": {"S3Bucket": "in", "InputFormat": "DYNAMODB_JSON"},
                    "OutputS3Configuration": {"S3Bucket": "out", "OutputType": ["ERROR"]}
                }
                """.formatted(table));
    }
}
