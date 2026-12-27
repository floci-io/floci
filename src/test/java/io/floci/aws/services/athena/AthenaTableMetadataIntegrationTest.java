package io.floci.aws.services.athena;

import io.floci.aws.services.glue.GlueCatalogPaginationTestSupport;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.athena.AthenaClient;
import software.amazon.awssdk.services.athena.model.InvalidRequestException;
import software.amazon.awssdk.services.athena.model.MetadataException;
import software.amazon.awssdk.services.athena.model.TableMetadata;

import java.util.List;
import java.util.function.BiConsumer;

import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@QuarkusTest
class AthenaTableMetadataIntegrationTest {

    private static final String ACCOUNT = "741648700007";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void sdkNarrowsTheListingByExpression() {
        withTables((client, database) -> {
            assertEquals(List.of("v_recent"), tableNames(client, database, "v_*"));
            assertEquals(List.of("orders"), tableNames(client, database, "orders|" + "w".repeat(249)));
            assertEquals(List.of("orders", "orders_old", "v_recent"), tableNames(client, database, ""));
            assertEquals(List.of("orders", "orders_old", "v_recent"), tableNames(client, database, null));
        });
    }

    @Test
    void sdkReceivesTheRefusalOfAnExpression() {
        withTables((client, database) -> {
            assertThrows(InvalidRequestException.class, () -> tableNames(client, database, "w".repeat(257)));

            MetadataException malformed = assertThrows(MetadataException.class,
                    () -> tableNames(client, database, "orders["));
            assertThat(malformed.awsErrorDetails().errorMessage(), containsString("Unclosed character class"));
        });
    }

    @Test
    void theRestRouteReadsTheExpressionFromItsQueryString() {
        withTables((client, database) -> given()
                .header("Authorization", "AWS4-HMAC-SHA256 Credential=" + ACCOUNT
                        + "/20260101/us-east-1/athena/aws4_request")
                .queryParam("Expression", "v_*")
            .when()
                .get("/data-catalogs/AwsDataCatalog/databases/" + database + "/tables")
            .then()
                .statusCode(200)
                .body("TableMetadataList.Name", contains("v_recent")));
    }

    private static List<String> tableNames(AthenaClient client, String database, String expression) {
        return client.listTableMetadata(request -> request.catalogName(AthenaService.DEFAULT_CATALOG)
                .databaseName(database).expression(expression)).tableMetadataList().stream()
                .map(TableMetadata::name).toList();
    }

    private static void withTables(BiConsumer<AthenaClient, String> action) {
        GlueCatalogPaginationTestSupport.withCatalog(ACCOUNT, "table_metadata_", (glue, database) -> {
            GlueCatalogPaginationTestSupport.createTables(glue, database, "orders", "orders_old", "v_recent");
            try (AthenaClient client = AwsTestClients.create(AthenaClient.builder(), ACCOUNT, Region.US_EAST_1)) {
                action.accept(client, database);
            }
        });
    }
}
