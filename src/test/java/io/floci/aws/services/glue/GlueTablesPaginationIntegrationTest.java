package io.floci.aws.services.glue;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.glue.GlueClient;
import software.amazon.awssdk.services.glue.model.GetTablesResponse;
import software.amazon.awssdk.services.glue.model.InvalidInputException;
import software.amazon.awssdk.services.glue.model.Table;

import java.util.List;
import java.util.function.BiConsumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class GlueTablesPaginationIntegrationTest {

    @Test
    void sdkTraversesAllTablesWithoutDuplicates() {
        withTables((client, database) -> {
            List<String> all = client.getTables(request -> request.databaseName(database))
                    .tableList().stream().map(Table::name).toList();
            assertEquals(3, all.size());
            GetTablesResponse first = client.getTables(request -> request
                    .databaseName(database).maxResults(1));
            assertEquals(all.subList(0, 1), first.tableList().stream().map(Table::name).toList());
            assertNotNull(first.nextToken());
            GetTablesResponse second = client.getTables(request -> request
                    .databaseName(database).maxResults(1).nextToken(first.nextToken()));
            assertEquals(all.subList(1, 2), second.tableList().stream().map(Table::name).toList());
            assertNotNull(second.nextToken());
            GetTablesResponse last = client.getTables(request -> request
                    .databaseName(database).maxResults(1).nextToken(second.nextToken()));
            assertEquals(all.subList(2, 3), last.tableList().stream().map(Table::name).toList());
            assertNull(last.nextToken());
            assertEquals(all, client.getTablesPaginator(request -> request
                    .databaseName(database).maxResults(2)).stream().flatMap(page -> page.tableList().stream())
                    .map(Table::name).toList());
            GetTablesResponse maximum = client.getTables(request -> request
                    .databaseName(database).maxResults(100));
            assertEquals(all, maximum.tableList().stream().map(Table::name).toList());
            assertNull(maximum.nextToken());
        });
    }

    @Test
    void sdkFiltersTablesByExpressionBeforePaginating() {
        GlueCatalogPaginationTestSupport.withCatalog("741648700006", "tables_expr_", (client, database) -> {
            for (String name : List.of("alpha", "beta", "bravo")) {
                client.createTable(request -> request.databaseName(database)
                        .tableInput(input -> input.name(name)));
            }

            GetTablesResponse first = client.getTables(request -> request
                    .databaseName(database).expression("b.*").maxResults(1));
            assertEquals(List.of("beta"), first.tableList().stream().map(Table::name).toList());
            assertNotNull(first.nextToken());

            assertThrows(InvalidInputException.class, () -> client.getTables(request -> request
                    .databaseName(database).expression("a.*").maxResults(1).nextToken(first.nextToken())));

            GetTablesResponse second = client.getTables(request -> request
                    .databaseName(database).expression("b.*").maxResults(1).nextToken(first.nextToken()));
            assertEquals(List.of("bravo"), second.tableList().stream().map(Table::name).toList());
            assertNull(second.nextToken());

            GetTablesResponse none = client.getTables(request -> request
                    .databaseName(database).expression("z.*"));
            assertTrue(none.tableList().isEmpty());
            assertNull(none.nextToken());

            GetTablesResponse unfiltered = client.getTables(request -> request
                    .databaseName(database).expression(""));
            assertEquals(List.of("alpha", "beta", "bravo"),
                    unfiltered.tableList().stream().map(Table::name).toList());
        });
    }

    @Test
    void sdkReadsAStarInTheExpressionAsAnyCharacters() {
        GlueCatalogPaginationTestSupport.withCatalog("741648700006", "tables_expr_star_", (client, database) -> {
            for (String name : List.of("orders", "sales", "sales_2020")) {
                client.createTable(request -> request.databaseName(database)
                        .tableInput(input -> input.name(name)));
            }

            assertEquals(List.of("orders", "sales", "sales_2020"), client.getTables(request -> request
                    .databaseName(database).expression("*")).tableList().stream().map(Table::name).toList());
            assertEquals(List.of("orders", "sales_2020"), client.getTables(request -> request
                    .databaseName(database).expression("*2020|orders")).tableList().stream().map(Table::name).toList());
            assertEquals(List.of("sales", "sales_2020"), client.getTablesPaginator(request -> request
                    .databaseName(database).expression("sales*").maxResults(1)).stream()
                    .flatMap(page -> page.tableList().stream()).map(Table::name).toList());
        });
    }

    @Test
    void sdkRejectsInvalidExpression() {
        GlueCatalogPaginationTestSupport.withCatalog("741648700006", "tables_expr_err_", (client, database) -> {
            InvalidInputException refused = assertThrows(InvalidInputException.class, () -> client.getTables(
                    request -> request.databaseName(database).expression("andes_[")));
            assertEquals("Unclosed character class near index 6\nandes_[\n      ^",
                    refused.awsErrorDetails().errorMessage());
        });
    }

    private static void withTables(BiConsumer<GlueClient, String> action) {
        GlueCatalogPaginationTestSupport.withCatalog("741648700006", "tables_", (client, database) -> {
            for (String name : List.of("first", "second", "third")) {
                client.createTable(request -> request.databaseName(database)
                        .tableInput(input -> input.name(name)));
            }
            action.accept(client, database);
        });
    }
}
