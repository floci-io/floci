package io.floci.aws.services.redshiftdata;

import io.floci.aws.core.common.jdbc.JdbcConnections;
import io.floci.aws.services.redshift.spectrum.SpectrumSession;
import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.InjectMock;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.h2.Driver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.redshiftdata.RedshiftDataClient;
import software.amazon.awssdk.services.redshiftdata.model.DescribeStatementResponse;
import software.amazon.awssdk.services.redshiftdata.model.GetStatementResultResponse;
import software.amazon.awssdk.services.redshiftdata.model.GetStatementResultV2Response;
import software.amazon.awssdk.services.redshiftdata.model.ResultFormatString;
import software.amazon.awssdk.services.redshiftdata.model.StatusString;
import software.amazon.awssdk.services.redshiftdata.model.ValidationException;

import java.net.URI;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

@QuarkusTest
class RedshiftDataResultFormatIntegrationTest {

    @TestHTTPResource("/")
    URI endpoint;

    @Inject
    RedshiftDataService service;

    @InjectMock
    RedshiftDataResourceResolver resolver;

    @InjectMock
    RedshiftDataConnectionFactory factory;

    @BeforeEach
    void setUp() throws SQLException {
        Driver.load();
        String url = "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE";
        when(resolver.resolve(any(), any(), any())).thenReturn(new RedshiftDataResourceResolver.DatabaseTarget(
                "arn:aws:redshift:us-east-1:000000000000:cluster:wh", "127.0.0.1", 5439, "dev", "admin", "x",
                new SpectrumSession("000000000000", "000000000000:wh", "dev", List.of(), false)));
        when(factory.open(any())).thenAnswer(invocation -> JdbcConnections.open(url, "sa", ""));
    }

    @AfterEach
    void clearStatements() {
        service.clear();
    }

    @Test
    void defaultJsonStatementKeepsTypedPagesAndRefusesV2() {
        try (RedshiftDataClient data = AwsTestClients.create(RedshiftDataClient.builder(), "test", Region.US_EAST_1, endpoint)) {
            String id = data.executeStatement(request -> request.clusterIdentifier("wh").database("dev")
                    .dbUser("admin").sql("SELECT * FROM SYSTEM_RANGE(1, 1001) ORDER BY 1")
                    .waitTimeSeconds(30)).id();
            assertFinished(data, id);
            assertThrows(ValidationException.class, () -> data.getStatementResultV2(request -> request.id(id)));

            GetStatementResultResponse first = data.getStatementResult(request -> request.id(id));
            assertEquals(1001L, first.totalNumRows());
            assertEquals(1000, first.records().size());
            assertEquals(1L, first.records().getFirst().getFirst().longValue());
            assertEquals(1000L, first.records().getLast().getFirst().longValue());
            assertNotNull(first.nextToken());
            GetStatementResultResponse last = data.getStatementResult(request -> request.id(id).nextToken(first.nextToken()));
            assertEquals(1001L, last.totalNumRows());
            assertEquals(1, last.records().size());
            assertEquals(1001L, last.records().getFirst().getFirst().longValue());
            assertNull(last.nextToken());
        }
    }

    @Test
    void csvBatchParentAndChildrenKeepTheirFormatAndRefuseV1() {
        try (RedshiftDataClient data = AwsTestClients.create(RedshiftDataClient.builder(), "test", Region.US_EAST_1, endpoint)) {
            String parent = data.batchExecuteStatement(request -> request.clusterIdentifier("wh").database("dev")
                    .dbUser("admin").resultFormat(ResultFormatString.CSV)
                    .sqls("SELECT 'a,b' AS name", "SELECT * FROM SYSTEM_RANGE(1, 1001) ORDER BY 1")
                    .waitTimeSeconds(30)).id();
            assertFinished(data, parent);
            assertEquals(2, data.describeStatement(request -> request.id(parent)).subStatements().size());
            for (String id : List.of(parent, parent + ":1", parent + ":2")) {
                assertThrows(ValidationException.class, () -> data.getStatementResult(request -> request.id(id)));
                GetStatementResultV2Response first = data.getStatementResultV2(request -> request.id(id));
                assertEquals(ResultFormatString.CSV, first.resultFormat());
                if (id.endsWith(":1")) {
                    assertEquals(1L, first.totalNumRows());
                    assertEquals(1, first.records().size());
                    assertEquals("\"a,b\"", first.records().getFirst().csvRecords());
                    assertNull(first.nextToken());
                } else {
                    assertEquals(1001L, first.totalNumRows());
                    assertEquals(1000, first.records().size());
                    assertEquals("1", first.records().getFirst().csvRecords());
                    assertEquals("1000", first.records().getLast().csvRecords());
                    assertNotNull(first.nextToken());
                    GetStatementResultV2Response last =
                            data.getStatementResultV2(request -> request.id(id).nextToken(first.nextToken()));
                    assertEquals(1001L, last.totalNumRows());
                    assertEquals(1, last.records().size());
                    assertEquals("1001", last.records().getFirst().csvRecords());
                    assertNull(last.nextToken());
                }
            }
        }
    }

    private static void assertFinished(RedshiftDataClient data, String id) {
        DescribeStatementResponse statement = data.describeStatement(request -> request.id(id));
        assertEquals(StatusString.FINISHED, statement.status(), statement.error());
    }
}
