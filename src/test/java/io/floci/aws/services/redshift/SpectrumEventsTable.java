package io.floci.aws.services.redshift;

import io.floci.aws.services.glue.GlueService;
import io.floci.aws.services.glue.model.Database;
import io.floci.aws.services.redshift.spectrum.ExternalStatement;
import io.floci.aws.services.redshift.spectrum.ExternalStatementParser;
import io.floci.aws.services.redshift.spectrum.GlueTableBuilder;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** The external table {@code lake.events}, CSV under a bucket's {@code events/}, which the Spectrum checks query. */
final class SpectrumEventsTable {

    private SpectrumEventsTable() {}

    /** Creates {@code databaseName} in the Glue catalog with the table in it. */
    static void create(GlueService glueService, String databaseName, String bucket) {
        Database database = new Database();
        database.setName(databaseName);
        glueService.createDatabase(database);
        ExternalStatement.CreateTable external = (ExternalStatement.CreateTable) new ExternalStatementParser()
                .parse("CREATE EXTERNAL TABLE lake.events (id INTEGER, amount INTEGER) "
                        + "ROW FORMAT DELIMITED FIELDS TERMINATED BY ',' STORED AS TEXTFILE LOCATION 's3://"
                        + bucket + "/events/'").orElseThrow();
        glueService.createTable(databaseName, GlueTableBuilder.toGlueTable(external));
    }

    static long sumAmount(Statement statement) throws SQLException {
        try (ResultSet rows = statement.executeQuery("SELECT SUM(amount) FROM lake.events")) {
            assertTrue(rows.next());
            return rows.getLong(1);
        }
    }
}
