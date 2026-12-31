package io.floci.aws.services.redshift.spectrum;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.glue.GlueService;
import io.floci.aws.services.glue.model.Column;
import io.floci.aws.services.glue.model.Partition;
import io.floci.aws.services.glue.model.StorageDescriptor;
import io.floci.aws.services.glue.model.Table;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.io.InputStream;
import java.util.List;
import java.util.Map;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

class ExternalMetadataWriterTest {
    private static final ExternalSchemaBinding BINDING = new ExternalSchemaBinding("000000000000",
            "000000000000:c", "dev", "analytics", "lake", "arn:aws:iam::000000000000:role/R");
    private final ExternalMetadataWriter writer = new ExternalMetadataWriter(UncheckedGlueCatalog.of(mock(GlueService.class)), JacksonConfig.jsonMapper());

    @Test
    void refreshSqlCallsPrivilegedWriterWithGlueMetadataPayload() {
        Column id = new Column();
        id.setName("id");
        id.setType("int");
        Column dt = new Column();
        dt.setName("dt");
        dt.setType("string");
        StorageDescriptor descriptor = new StorageDescriptor();
        descriptor.setLocation("s3://bucket/o'brien/");
        descriptor.setColumns(List.of(id));
        Table table = new Table();
        table.setName("events");
        table.setStorageDescriptor(descriptor);
        table.setPartitionKeys(List.of(dt));
        table.setParameters(Map.of("EXTERNAL", "TRUE"));
        Partition partition = new Partition();
        partition.setValues(List.of("2024-01-01"));

        String sql = writer.refreshSql(BINDING, List.of(table), Map.of("events", List.of(partition)));

        assertThat(sql, containsString("SELECT floci_internal.refresh_external_catalog(E'analytics'"));
        assertThat(sql, containsString("IAM_ROLE"));
        assertThat(sql, containsString("\"location\":\"s3://bucket/o''brien/\""));
        assertThat(sql, containsString("\"columnname\":\"id\",\"external_type\":\"int\""));
        assertThat(sql, containsString("\"columnname\":\"dt\",\"external_type\":\"string\""));
        assertThat(sql, containsString("2024-01-01"));
        assertThat(sql.contains("INSERT INTO floci_internal."), equalTo(false));
    }

    @Test
    void kinesisSchemaListsAsKindNineWithItsRoleAndNoTables() {
        KinesisSchemaBinding kinesis = new KinesisSchemaBinding("000000000000", "000000000000:c", "dev", "kds",
                "us-west-2", "arn:aws:iam::000000000000:role/R");

        String sql = writer.refreshKinesisSql(kinesis);

        assertThat(sql, containsString("SELECT floci_internal.refresh_external_catalog(E'kds'"));
        assertThat(sql, containsString("\"eskind\":9"));
        assertThat(sql, containsString("\"databasename\":\"\""));
        assertThat(sql, containsString("IAM_ROLE"));
        assertThat(sql, containsString("\"tables\":[]"));
    }

    @Test
    void postgresFederatedSchemaListsAsKindThreeWithItsSourceDatabaseAndOptions() throws Exception {
        FederatedSchemaBinding binding = new FederatedSchemaBinding("000000000000", "000000000000:c", "dev", "apg",
                FederatedEngine.POSTGRES, "orders", "sales", "db.example.com", 5433,
                "arn:aws:iam::000000000000:role/R", "arn:aws:secretsmanager:us-east-1:000000000000:secret:s");

        JsonNode payload = refreshPayload("apg", writer.refreshFederatedSql(binding));
        JsonNode options = JacksonConfig.jsonMapper().readTree(payload.path("esoptions").asString());

        assertEquals(3, payload.path("eskind").asInt());
        assertEquals("orders", payload.path("databasename").asString());
        assertEquals("sales", options.path("SCHEMA").asString());
        assertEquals("db.example.com", options.path("URI").asString());
        assertEquals(5433, options.path("PORT").asInt());
        assertEquals("arn:aws:iam::000000000000:role/R", options.path("IAM_ROLE").asString());
        assertEquals("arn:aws:secretsmanager:us-east-1:000000000000:secret:s", options.path("SECRET_ARN").asString());
        assertEquals(0, payload.path("tables").size());
        assertEquals(0, payload.path("columns").size());
    }

    @Test
    void postgresFederatedSchemaPopulatesTablesAndColumnsWhenProvided() throws Exception {
        FederatedSchemaBinding binding = new FederatedSchemaBinding("000000000000", "000000000000:c", "dev", "apg",
                FederatedEngine.POSTGRES, "orders", "sales", "db.example.com", 5433,
                "arn:aws:iam::000000000000:role/R", "arn:aws:secretsmanager:us-east-1:000000000000:secret:s");
        List<ExternalMetadataWriter.FederatedTableMetadata> tables = List.of(
                new ExternalMetadataWriter.FederatedTableMetadata("items", "TABLE", List.of(
                        new ExternalMetadataWriter.FederatedColumnMetadata("id", "INTEGER", false),
                        new ExternalMetadataWriter.FederatedColumnMetadata("payload", "VARCHAR(65535)", true))));

        JsonNode payload = refreshPayload("apg", writer.refreshFederatedSql(binding, tables));

        assertEquals(1, payload.path("tables").size());
        assertEquals("items", payload.path("tables").get(0).path("tablename").asString());
        assertEquals("TABLE", payload.path("tables").get(0).path("tabletype").asString());
        assertEquals(2, payload.path("columns").size());
        assertEquals("id", payload.path("columns").get(0).path("columnname").asString());
        assertEquals("INTEGER", payload.path("columns").get(0).path("external_type").asString());
        assertEquals("false", payload.path("columns").get(0).path("is_nullable").asString());
        assertEquals("payload", payload.path("columns").get(1).path("columnname").asString());
        assertEquals("true", payload.path("columns").get(1).path("is_nullable").asString());
    }

    @Test
    void mysqlFederatedSchemaListsAsKindEightWithoutASchemaOption() throws Exception {
        FederatedSchemaBinding binding = new FederatedSchemaBinding("000000000000", "000000000000:c", "dev", "ams",
                FederatedEngine.MYSQL, "shop", null, "mysql.example.com", 3306,
                "arn:aws:iam::000000000000:role/R", "arn:aws:secretsmanager:us-east-1:000000000000:secret:s");

        JsonNode payload = refreshPayload("ams", writer.refreshFederatedSql(binding));
        JsonNode options = JacksonConfig.jsonMapper().readTree(payload.path("esoptions").asString());

        assertEquals(8, payload.path("eskind").asInt());
        assertEquals("shop", payload.path("databasename").asString());
        assertThat(options.has("SCHEMA"), equalTo(false));
        assertEquals(3306, options.path("PORT").asInt());
    }

    @Test
    void mskSchemaListsAsKindTenWithItsOptionsAndNoTables() throws Exception {
        String clusterArn = "arn:aws:kafka:us-east-1:000000000000:cluster/orders/abc-123";
        MskSchemaBinding msk = new MskSchemaBinding("000000000000", "000000000000:c", "dev", "msk",
                "arn:aws:iam::000000000000:role/R", "IAM", clusterArn);

        String sql = writer.refreshMskSql(msk);
        JsonNode payload = refreshPayload("msk", sql);
        JsonNode options = JacksonConfig.jsonMapper().readTree(payload.path("esoptions").asString());

        assertEquals(10, payload.path("eskind").asInt());
        assertEquals("", payload.path("databasename").asString());
        assertEquals("arn:aws:iam::000000000000:role/R", options.path("IAM_ROLE").asString());
        assertEquals("IAM", options.path("AUTHENTICATION").asString());
        assertEquals(clusterArn, options.path("CLUSTER_ARN").asString());
        assertThat(options.has("PARTITION"), equalTo(false));
        assertEquals(0, payload.path("tables").size());
        assertEquals(0, payload.path("columns").size());
        assertEquals(0, payload.path("partitions").size());
    }

    @Test
    void glueSchemaPayloadLeavesTheKindToTheViewDefault() {
        String sql = writer.refreshSql(BINDING, List.of(), Map.of());

        assertThat(sql.contains("eskind"), equalTo(false));
    }

    @Test
    void refreshSqlUsesPartitionStorageSettings() throws Exception {
        StorageDescriptor tableDescriptor = new StorageDescriptor();
        tableDescriptor.setSerdeInfo(serdeInfo("table-serde", Map.of("source", "table")));
        tableDescriptor.setCompressed(false);
        Table table = new Table();
        table.setName("events");
        table.setStorageDescriptor(tableDescriptor);

        StorageDescriptor partitionDescriptor = new StorageDescriptor();
        partitionDescriptor.setSerdeInfo(serdeInfo("partition-serde", Map.of("source", "partition")));
        partitionDescriptor.setCompressed(true);
        Partition partition = new Partition();
        partition.setValues(List.of("2024-01-01"));
        partition.setStorageDescriptor(partitionDescriptor);

        String sql = writer.refreshSql(BINDING, List.of(table), Map.of("events", List.of(partition)));
        JsonNode partitionRow = refreshPayload(sql).path("partitions").get(0);

        assertEquals("partition-serde", partitionRow.path("serialization_lib").asString());
        assertEquals("{\"source\":\"partition\"}", partitionRow.path("serde_parameters").asString());
        assertEquals(1, partitionRow.path("compressed").asInt());
    }

    @Test
    void refreshSqlFallsBackToTableSettingsOmittedFromPartitionDescriptor() throws Exception {
        StorageDescriptor tableDescriptor = new StorageDescriptor();
        tableDescriptor.setSerdeInfo(serdeInfo("table-serde", Map.of("source", "table")));
        tableDescriptor.setCompressed(true);
        Table table = new Table();
        table.setName("events");
        table.setStorageDescriptor(tableDescriptor);

        StorageDescriptor partitionDescriptor = new StorageDescriptor();
        partitionDescriptor.setLocation("s3://bucket/events/date=2024-01-01/");
        Partition partition = new Partition();
        partition.setValues(List.of("2024-01-01"));
        partition.setStorageDescriptor(partitionDescriptor);

        String sql = writer.refreshSql(BINDING, List.of(table), Map.of("events", List.of(partition)));
        JsonNode partitionRow = refreshPayload(sql).path("partitions").get(0);

        assertEquals("table-serde", partitionRow.path("serialization_lib").asString());
        assertEquals("{\"source\":\"table\"}", partitionRow.path("serde_parameters").asString());
        assertEquals(1, partitionRow.path("compressed").asInt());
    }

    @Test
    void refreshSqlPreservesExplicitlyEmptyPartitionSerdeParameters() throws Exception {
        StorageDescriptor tableDescriptor = new StorageDescriptor();
        tableDescriptor.setSerdeInfo(serdeInfo("table-serde", Map.of("field.delim", "|")));
        Table table = new Table();
        table.setName("events");
        table.setStorageDescriptor(tableDescriptor);

        StorageDescriptor partitionDescriptor = new StorageDescriptor();
        partitionDescriptor.setSerdeInfo(serdeInfo("partition-serde", Map.of()));
        Partition partition = new Partition();
        partition.setValues(List.of("2024-01-01"));
        partition.setStorageDescriptor(partitionDescriptor);

        String sql = writer.refreshSql(BINDING, List.of(table), Map.of("events", List.of(partition)));
        JsonNode partitionRow = refreshPayload(sql).path("partitions").get(0);

        assertEquals("{}", partitionRow.path("serde_parameters").asString());
    }

    @Test
    void refreshPreservesBackslashesAndApostrophesInJsonPayload() throws Exception {
        StorageDescriptor descriptor = new StorageDescriptor();
        descriptor.setLocation("s3://bucket/o'brien\\new/");
        Table table = new Table();
        table.setName("events");
        table.setStorageDescriptor(descriptor);

        String sql = writer.refreshSql(BINDING, List.of(table), Map.of());

        assertEquals(descriptor.getLocation(), refreshPayload(sql).path("tables").get(0).path("location").asString());
    }

    @Test
    void purgeEscapesApostrophesAndBackslashes() {
        assertEquals("SELECT floci_internal.purge_external_schema(E'o''brien\\\\lake')",
                writer.purgeSql("o'brien\\lake"));
    }

    @Test
    void purgePreservesNullAsAnEmptySchemaName() {
        assertEquals("SELECT floci_internal.purge_external_schema(E'')", writer.purgeSql(null));
    }

    @Test
    void purgeCallsPrivilegedWriterForOneSchema() {
        String sql = writer.purgeSql("analytics");
        assertThat(sql, containsString("SELECT floci_internal.purge_external_schema(E'analytics')"));
        assertThat(sql.contains("DELETE FROM floci_internal."), equalTo(false));
    }

    @Test
    void purgeToleratesMissingBootstrapTables() {
        BackendSql missingTable = new BackendSql() {
            @Override
            public void execute(String sql) {
                throw new SpectrumReadException("42P01", "metadata table missing");
            }

            @Override
            public long copyIn(String copySql, InputStream data) {
                return 0;
            }
        };
        assertDoesNotThrow(() -> writer.purge(missingTable, "analytics"));
    }

    @Test
    void refreshPropagatesMissingBootstrapTables() {
        BackendSql missingTable = new BackendSql() {
            @Override
            public void execute(String sql) {
                throw new SpectrumReadException("42P01", "metadata table missing");
            }

            @Override
            public long copyIn(String copySql, InputStream data) {
                return 0;
            }
        };

        SpectrumReadException exception = assertThrows(SpectrumReadException.class,
                () -> writer.refresh(missingTable, null, BINDING));

        assertEquals("42P01", exception.sqlState());
    }

    private static StorageDescriptor.SerDeInfo serdeInfo(String library, Map<String, String> parameters) {
        StorageDescriptor.SerDeInfo serdeInfo = new StorageDescriptor.SerDeInfo();
        serdeInfo.setSerializationLibrary(library);
        serdeInfo.setParameters(parameters);
        return serdeInfo;
    }

    private JsonNode refreshPayload(String sql) throws Exception {
        return refreshPayload("analytics", sql);
    }

    private JsonNode refreshPayload(String schemaName, String sql) throws Exception {
        String prefix = "SELECT floci_internal.refresh_external_catalog(E'" + schemaName + "', E'";
        String payloadEnd = "'::jsonb)";
        String escapedJson = sql.substring(prefix.length(), sql.lastIndexOf(payloadEnd));
        return JacksonConfig.jsonMapper().readTree(escapedJson.replace("''", "'").replace("\\\\", "\\"));
    }

    @Test
    void schemaOptionsNameTheCatalogRoleWhenTheSchemaHasOne() throws Exception {
        String catalogRole = "arn:aws:iam::000000000000:role/C,arn:aws:iam::111122223333:role/Catalog";
        ExternalSchemaBinding binding = new ExternalSchemaBinding(BINDING.accountId(), BINDING.clusterKey(), "dev",
                "analytics", "lake", BINDING.iamRoleArn(), catalogRole);

        JsonNode with = refreshPayload("analytics", writer.refreshSql(binding, List.of(), Map.of()));
        JsonNode without = refreshPayload("analytics", writer.refreshSql(BINDING, List.of(), Map.of()));

        assertEquals(catalogRole, JacksonConfig.jsonMapper().readTree(with.path("esoptions").asString())
                .path("CATALOG_ROLE").asString());
        assertEquals("{\"IAM_ROLE\":\"" + BINDING.iamRoleArn() + "\"}", without.path("esoptions").asString());
    }
}
