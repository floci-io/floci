package io.floci.aws.services.redshiftdata;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.InjectMock;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.redshiftdata.RedshiftDataClient;
import software.amazon.awssdk.services.redshiftdata.model.GetStatementResultResponse;
import software.amazon.awssdk.services.redshiftdata.model.GetStatementResultV2Response;
import software.amazon.awssdk.services.redshiftdata.model.ResultFormatString;
import software.amazon.awssdk.services.redshiftdata.model.ValidationException;

import java.net.URI;
import java.sql.SQLException;
import java.util.List;

import static io.floci.aws.services.redshiftdata.RedshiftDataIntegrationFixture.finished;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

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

    @Inject
    RegionResolver regions;

    @BeforeEach
    void setUp() throws SQLException {
        RedshiftDataIntegrationFixture.configureH2(factory);
        RedshiftDataIntegrationFixture.configureResolver(resolver, regions);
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
            finished(data, id);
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
            finished(data, parent);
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

    @Test
    void executeRejectsUnsupportedResultFormat() {
        try (RedshiftDataClient data = AwsTestClients.create(RedshiftDataClient.builder(), "test", Region.US_EAST_1, endpoint)) {
            assertThrows(ValidationException.class, () -> data.executeStatement(request -> request.clusterIdentifier("wh")
                    .database("dev").dbUser("admin").sql("SELECT 42").resultFormat("XML")));
            assertEquals(0, data.listStatements(request -> request.maxResults(100)).statements().size());
        }
    }

    @Test
    void batchExecuteRejectsUnsupportedResultFormat() {
        try (RedshiftDataClient data = AwsTestClients.create(RedshiftDataClient.builder(), "test", Region.US_EAST_1, endpoint)) {
            assertThrows(ValidationException.class, () -> data.batchExecuteStatement(request -> request.clusterIdentifier("wh")
                    .database("dev").dbUser("admin").sqls("SELECT 42").resultFormat("XML")));
            assertEquals(0, data.listStatements(request -> request.maxResults(100)).statements().size());
        }
    }
}
