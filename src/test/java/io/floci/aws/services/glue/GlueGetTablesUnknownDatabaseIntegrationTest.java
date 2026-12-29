package io.floci.aws.services.glue;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.GlueCatalogFixtures;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.glue.GlueClient;
import software.amazon.awssdk.services.glue.model.EntityNotFoundException;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class GlueGetTablesUnknownDatabaseIntegrationTest {

    @Test
    void getTablesOfAnUnknownDatabaseIsEntityNotFound() {
        String database = "missing_" + UUID.randomUUID().toString().replace("-", "");
        try (GlueClient client = AwsTestClients.create(GlueClient.builder(), "814800000003", Region.US_EAST_1)) {
            EntityNotFoundException failure = assertThrows(EntityNotFoundException.class,
                    () -> client.getTables(request -> request.databaseName(database)));
            assertEquals(400, failure.statusCode());
            assertTrue(failure.getMessage().contains(database));
        }
    }

    @Test
    void getTablesOfAnEmptyDatabaseIsAnEmptyList() {
        GlueCatalogFixtures.withCatalog("814800000003", "empty_tables_", (client, database) ->
                assertTrue(client.getTables(request -> request.databaseName(database)).tableList().isEmpty()));
    }
}
