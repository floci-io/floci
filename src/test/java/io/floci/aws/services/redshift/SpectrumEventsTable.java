package io.floci.aws.services.redshift;

import io.floci.aws.services.glue.GlueService;
import io.floci.aws.services.glue.model.Database;
import io.floci.aws.services.glue.model.Table;
import io.floci.aws.services.redshift.spectrum.ExternalStatement;
import io.floci.aws.services.redshift.spectrum.ExternalStatementParser;
import io.floci.aws.services.redshift.spectrum.GlueTableBuilder;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** The external table {@code lake.events}, CSV under a bucket's {@code events/}, which the Spectrum checks query. */
public final class SpectrumEventsTable {

    private SpectrumEventsTable() {}

    /** Creates {@code databaseName} in the Glue catalog with the table in it. */
    public static void create(GlueService glueService, String databaseName, String bucket) {
        createTable(glueService, databaseName, bucket, "");
    }

    /** As {@link #create}, with the table partitioned by {@code day} and holding the partition {@code events/day=1/}. */
    public static void createPartitioned(GlueService glueService, String databaseName, String bucket) {
        Table table = createTable(glueService, databaseName, bucket, "PARTITIONED BY (day INTEGER) ");
        glueService.createPartition(databaseName, table.getName(), GlueTableBuilder.toGluePartition(table,
                new ExternalStatement.PartitionSpec(Map.of("day", "1"), "s3://" + bucket + "/events/day=1/")));
    }

    private static Table createTable(GlueService glueService, String databaseName, String bucket, String partitionedBy) {
        Database database = new Database();
        database.setName(databaseName);
        glueService.createDatabase(database);
        ExternalStatement.CreateTable external = (ExternalStatement.CreateTable) new ExternalStatementParser()
                .parse("CREATE EXTERNAL TABLE lake.events (id INTEGER, amount INTEGER) " + partitionedBy
                        + "ROW FORMAT DELIMITED FIELDS TERMINATED BY ',' STORED AS TEXTFILE LOCATION 's3://"
                        + bucket + "/events/'").orElseThrow();
        Table table = GlueTableBuilder.toGlueTable(external);
        glueService.createTable(databaseName, table);
        return table;
    }

    static long sumAmount(Statement statement) throws SQLException {
        try (ResultSet rows = statement.executeQuery("SELECT SUM(amount) FROM lake.events")) {
            assertTrue(rows.next());
            return rows.getLong(1);
        }
    }
}
