package io.floci.aws.services.athena;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.GlueCatalogFixtures;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.hamcrest.Matcher;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.athena.AthenaClient;
import software.amazon.awssdk.services.athena.model.Database;
import software.amazon.awssdk.services.athena.model.InvalidRequestException;
import software.amazon.awssdk.services.athena.model.ListTableMetadataRequest;
import software.amazon.awssdk.services.athena.model.ListTableMetadataResponse;
import software.amazon.awssdk.services.athena.model.MetadataException;
import software.amazon.awssdk.services.athena.model.TableMetadata;

import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import static io.floci.aws.services.athena.AthenaTableMetadataFixtures.LONGEST_PATTERN;
import static io.floci.aws.services.athena.AthenaTableMetadataFixtures.MALFORMED_PATTERN;
import static io.floci.aws.services.athena.AthenaTableMetadataFixtures.NAMES;
import static io.floci.aws.services.athena.AthenaTableMetadataFixtures.TABLE;
import static io.floci.aws.services.athena.AthenaTableMetadataFixtures.TOO_LONG_PATTERN;
import static io.floci.aws.services.athena.AthenaTableMetadataFixtures.VIEW;
import static io.floci.aws.services.athena.AthenaTableMetadataFixtures.VIEW_PATTERN;
import static io.floci.aws.services.athena.AthenaTableMetadataFixtures.relayedMissingDatabase;
import static io.floci.aws.services.athena.AthenaTableMetadataFixtures.relayedMissingTable;
import static io.floci.aws.services.athena.AthenaTableMetadataFixtures.relayedRefusal;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@QuarkusTest
class AthenaTableMetadataIntegrationTest {

    private static final String ACCOUNT = "741648700007";
    private static final String OTHER_ACCOUNT = "741648700008";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void sdkNarrowsTheListingByExpression() {
        withTables((client, database) -> {
            assertEquals(List.of(VIEW), tableNames(client, database, VIEW_PATTERN));
            assertEquals(List.of(TABLE), tableNames(client, database, LONGEST_PATTERN));
            assertEquals(NAMES, tableNames(client, database, ""));
            assertEquals(NAMES, tableNames(client, database, null));
        });
    }

    @Test
    void sdkReceivesTheRefusalOfAnExpression() {
        withTables((client, database) -> {
            assertThrows(InvalidRequestException.class, () -> tableNames(client, database, TOO_LONG_PATTERN));

            assertMetadataRefused(() -> tableNames(client, database, MALFORMED_PATTERN), relayedRefusal());
        });
    }

    @Test
    void sdkReadsADatabase() {
        GlueCatalogFixtures.withCatalog(ACCOUNT, "get_database_", (glue, database) -> {
            glue.updateDatabase(request -> request.name(database).databaseInput(input -> input.name(database)
                    .description("Returned orders").locationUri("s3://bucket/returns/")
                    .parameters(Map.of("owner", "Alice"))));

            withAthena(client -> assertEquals(Database.builder().name(database).description("Returned orders")
                    .parameters(Map.of("owner", "Alice")).build(), readDatabase(client, database)));
        });
    }

    @Test
    void sdkReceivesTheRefusalOfAMissingDatabaseOrTable() {
        withTables((client, database) -> {
            String missing = database + "_absent";

            assertMetadataRefused(() -> readDatabase(client, missing), relayedMissingDatabase(missing));
            assertMetadataRefused(() -> tableNames(client, missing, null), relayedMissingDatabase(missing));
            for (String name : List.of(database, missing)) {
                assertMetadataRefused(() -> client.getTableMetadata(request -> request
                        .catalogName(AthenaService.DEFAULT_CATALOG).databaseName(name).tableName("absent_table")),
                        relayedMissingTable());
            }
        });
    }

    @Test
    void theRestRouteReadsTheExpressionFromItsQueryString() {
        withTables((client, database) -> restListing(database, Map.of("Expression", VIEW_PATTERN))
                .body("TableMetadataList.Name", contains(VIEW)));
    }

    @Test
    void sdkPagesTheListing() {
        withTables((client, database) -> {
            List<ListTableMetadataResponse> pages = client.listTableMetadataPaginator(request -> request
                    .catalogName(AthenaService.DEFAULT_CATALOG).databaseName(database).maxResults(2)).stream().toList();

            assertEquals(List.of(NAMES.subList(0, 2), NAMES.subList(2, 3)),
                    pages.stream().map(AthenaTableMetadataIntegrationTest::tableNames).toList());
        });
    }

    @Test
    void sdkReceivesTheRefusalOfATokenFromAnotherAccountOrRegion() {
        withTables((client, database) -> {
            ListTableMetadataRequest firstPage = ListTableMetadataRequest.builder()
                    .catalogName(AthenaService.DEFAULT_CATALOG).databaseName(database).maxResults(2).build();
            ListTableMetadataRequest nextPage = firstPage.toBuilder()
                    .nextToken(client.listTableMetadata(firstPage).nextToken()).build();
            assertEquals(NAMES.subList(2, 3), tableNames(client.listTableMetadata(nextPage)));

            assertTokenRefused(OTHER_ACCOUNT, Region.US_EAST_1, nextPage);
            assertTokenRefused(ACCOUNT, Region.EU_WEST_1, nextPage);
        });
    }

    /** Asserts that the account and Region refuse the token of {@code page}, for a database they hold too. */
    private static void assertTokenRefused(String account, Region region, ListTableMetadataRequest page) {
        GlueCatalogFixtures.withDatabase(account, region, page.databaseName(), glue -> {
            try (AthenaClient client = AwsTestClients.create(AthenaClient.builder(), account, region)) {
                InvalidRequestException refused = assertThrows(InvalidRequestException.class,
                        () -> client.listTableMetadata(page));
                assertEquals("Invalid NextToken.", refused.awsErrorDetails().errorMessage());
            }
        });
    }

    @Test
    void theRestRouteReadsThePageFromItsQueryString() {
        withTables((client, database) -> {
            String token = restListing(database, Map.of("MaxResults", 2))
                    .body("TableMetadataList.Name", contains(NAMES.get(0), NAMES.get(1)))
                    .extract().path("NextToken");

            restListing(database, Map.of("MaxResults", 2, "NextToken", token))
                    .body("TableMetadataList.Name", contains(NAMES.get(2)))
                    .body("$", not(hasKey("NextToken")));
        });
    }

    private static void assertMetadataRefused(Executable call, Matcher<String> message) {
        assertThat(assertThrows(MetadataException.class, call).awsErrorDetails().errorMessage(), message);
    }

    private static ValidatableResponse restListing(String database, Map<String, ?> query) {
        return given()
                .header("Authorization", "AWS4-HMAC-SHA256 Credential=" + ACCOUNT
                        + "/20260101/us-east-1/athena/aws4_request")
                .queryParams(query)
            .when()
                .get("/data-catalogs/AwsDataCatalog/databases/" + database + "/tables")
            .then()
                .statusCode(200);
    }

    private static Database readDatabase(AthenaClient client, String database) {
        return client.getDatabase(request -> request.catalogName(AthenaService.DEFAULT_CATALOG)
                .databaseName(database)).database();
    }

    private static List<String> tableNames(AthenaClient client, String database, String expression) {
        return tableNames(client.listTableMetadata(request -> request.catalogName(AthenaService.DEFAULT_CATALOG)
                .databaseName(database).expression(expression)));
    }

    private static List<String> tableNames(ListTableMetadataResponse page) {
        return page.tableMetadataList().stream().map(TableMetadata::name).toList();
    }

    private static void withTables(BiConsumer<AthenaClient, String> action) {
        GlueCatalogFixtures.withCatalog(ACCOUNT, "table_metadata_", (glue, database) -> {
            GlueCatalogFixtures.createTables(glue, database, NAMES.toArray(String[]::new));
            withAthena(client -> action.accept(client, database));
        });
    }

    private static void withAthena(Consumer<AthenaClient> action) {
        try (AthenaClient client = AwsTestClients.create(AthenaClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            action.accept(client);
        }
    }
}
