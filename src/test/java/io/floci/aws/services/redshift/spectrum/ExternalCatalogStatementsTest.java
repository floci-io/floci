package io.floci.aws.services.redshift.spectrum;

import io.floci.aws.core.common.RequestResources;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ExternalCatalogStatementsTest {

    private static final String ACCOUNT = "000000000000";
    private static final String CATALOG_ACCOUNT = "111122223333";
    private static final String CATALOG = "arn:aws:glue:us-east-1:" + CATALOG_ACCOUNT + ":catalog";
    private static final String DATABASE = "arn:aws:glue:us-east-1:" + CATALOG_ACCOUNT + ":database/sales";
    private static final String TABLE = "arn:aws:glue:us-east-1:" + CATALOG_ACCOUNT + ":table/sales/orders";

    private final ExternalStatementParser parser = new ExternalStatementParser();
    private final ExternalCatalogStatements statements = new ExternalCatalogStatements(parser);
    private final ExternalSchemaBinding binding = new ExternalSchemaBinding(ACCOUNT, ACCOUNT + ":c", "dev", "lake",
            "Sales", "arn:aws:iam::" + ACCOUNT + ":role/R", "arn:aws:iam::" + CATALOG_ACCOUNT + ":role/Catalog");

    @Test
    void creatingASchemaWithItsDatabaseGetsAndCreatesTheDatabaseInTheCatalogOfTheCatalogRole() {
        assertEquals(List.of(request("glue:GetDatabase", DATABASE), request("glue:GetDatabase", CATALOG),
                        request("glue:CreateDatabase", DATABASE), request("glue:CreateDatabase", CATALOG)),
                requests("CREATE EXTERNAL SCHEMA lake FROM DATA CATALOG DATABASE 'Sales' IAM_ROLE "
                        + "'arn:aws:iam::" + ACCOUNT + ":role/R' CREATE EXTERNAL DATABASE IF NOT EXISTS"));
    }

    @Test
    void aStatementOfAFormTheGuideGivesNoPolicyForMakesNoRequest() {
        assertTrue(requests("CREATE EXTERNAL SCHEMA lake FROM DATA CATALOG DATABASE 'Sales' IAM_ROLE "
                + "'arn:aws:iam::" + ACCOUNT + ":role/R'").isEmpty());
        assertTrue(requests("DROP SCHEMA lake").isEmpty());
    }

    @Test
    void creatingATableCreatesItInTheSchemasDatabase() {
        assertEquals(List.of(request("glue:CreateTable", CATALOG), request("glue:CreateTable", DATABASE),
                        request("glue:CreateTable", TABLE)),
                requests("CREATE EXTERNAL TABLE lake.Orders (id INT) STORED AS PARQUET LOCATION 's3://b/orders/'"));
    }

    @Test
    void droppingATableDeletesIt() {
        assertEquals(List.of(request("glue:DeleteTable", CATALOG), request("glue:DeleteTable", DATABASE),
                request("glue:DeleteTable", TABLE)), requests("DROP TABLE lake.orders"));
    }

    @Test
    void addingPartitionsGetsTheTableAndCreatesThemInABatchWhateverTheValuesAreWrittenAs() {
        List<RequestResources.StatementRequest> expected = List.of(request("glue:GetTable", CATALOG),
                request("glue:GetTable", DATABASE), request("glue:GetTable", TABLE),
                request("glue:BatchCreatePartition", CATALOG), request("glue:BatchCreatePartition", DATABASE),
                request("glue:BatchCreatePartition", TABLE));

        assertEquals(expected, requests("ALTER TABLE lake.orders ADD PARTITION (part='0') LOCATION 's3://b/0/'"));
        assertEquals(expected, requests("ALTER TABLE lake.orders ADD IF NOT EXISTS PARTITION (part=0) "
                + "LOCATION 's3://b/0/' PARTITION (part=1) LOCATION 's3://b/1/'"));
    }

    @Test
    void aStatementIsOfAnExamplesFormOnlyWithEachClauseTheExampleHas() {
        ExternalStatement.CreateSchema withDatabase = new ExternalStatement.CreateSchema("s", "d", "r", null, true,
                false);
        ExternalStatement.CreateSchema withoutDatabase = new ExternalStatement.CreateSchema("s", "d", "r", null, false,
                false);

        assertTrue(ExternalCatalogStatements.ofForm(withDatabase, withoutDatabase));
        assertFalse(ExternalCatalogStatements.ofForm(withoutDatabase, withDatabase));
        assertFalse(ExternalCatalogStatements.ofForm(new ExternalStatement.DropTable("s", "t", false, false),
                withDatabase));
    }

    private List<RequestResources.StatementRequest> requests(String sql) {
        return statements.requests(parser.parse(sql).orElseThrow(), binding, "aws", "us-east-1");
    }

    private static RequestResources.StatementRequest request(String action, String resource) {
        return new RequestResources.StatementRequest(action, resource);
    }
}
