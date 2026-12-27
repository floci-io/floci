package io.floci.aws.services.athena;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.GlueCatalogFixtures;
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

import static io.floci.aws.services.athena.AthenaTableMetadataFixtures.LONGEST_PATTERN;
import static io.floci.aws.services.athena.AthenaTableMetadataFixtures.MALFORMED_PATTERN;
import static io.floci.aws.services.athena.AthenaTableMetadataFixtures.NAMES;
import static io.floci.aws.services.athena.AthenaTableMetadataFixtures.TABLE;
import static io.floci.aws.services.athena.AthenaTableMetadataFixtures.TOO_LONG_PATTERN;
import static io.floci.aws.services.athena.AthenaTableMetadataFixtures.VIEW;
import static io.floci.aws.services.athena.AthenaTableMetadataFixtures.VIEW_PATTERN;
import static io.floci.aws.services.athena.AthenaTableMetadataFixtures.relayedRefusal;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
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

            MetadataException malformed = assertThrows(MetadataException.class,
                    () -> tableNames(client, database, MALFORMED_PATTERN));
            assertThat(malformed.awsErrorDetails().errorMessage(), relayedRefusal());
        });
    }

    @Test
    void theRestRouteReadsTheExpressionFromItsQueryString() {
        withTables((client, database) -> given()
                .header("Authorization", "AWS4-HMAC-SHA256 Credential=" + ACCOUNT
                        + "/20260101/us-east-1/athena/aws4_request")
                .queryParam("Expression", VIEW_PATTERN)
            .when()
                .get("/data-catalogs/AwsDataCatalog/databases/" + database + "/tables")
            .then()
                .statusCode(200)
                .body("TableMetadataList.Name", contains(VIEW)));
    }

    private static List<String> tableNames(AthenaClient client, String database, String expression) {
        return client.listTableMetadata(request -> request.catalogName(AthenaService.DEFAULT_CATALOG)
                .databaseName(database).expression(expression)).tableMetadataList().stream()
                .map(TableMetadata::name).toList();
    }

    private static void withTables(BiConsumer<AthenaClient, String> action) {
        GlueCatalogFixtures.withCatalog(ACCOUNT, "table_metadata_", (glue, database) -> {
            GlueCatalogFixtures.createTables(glue, database, NAMES.toArray(String[]::new));
            try (AthenaClient client = AwsTestClients.create(AthenaClient.builder(), ACCOUNT, Region.US_EAST_1)) {
                action.accept(client, database);
            }
        });
    }
}
