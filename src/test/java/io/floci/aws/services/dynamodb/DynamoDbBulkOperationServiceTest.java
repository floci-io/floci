package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.dynamodb.model.BulkOperationDescription;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.MutableClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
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
        DynamoDbBulkCallerAccess callerAccess = mock(DynamoDbBulkCallerAccess.class);
        when(callerAccess.currentCaller()).thenReturn(DynamoDbBulkCallerAccess.Caller.UNCHECKED);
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
