package io.floci.aws.services.redshift.spectrum;

import io.floci.aws.core.common.PostgresWire;
import io.floci.aws.services.glue.GlueService;
import io.floci.aws.services.glue.model.Column;
import io.floci.aws.services.glue.model.Partition;
import io.floci.aws.services.glue.model.StorageDescriptor;
import io.floci.aws.services.glue.model.Table;
import io.floci.aws.services.redshift.proxy.RedshiftRoleCaller;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Mirrors Glue metadata into the tables exposed by the SVV external catalog views. */
@ApplicationScoped
public class ExternalMetadataWriter {
    private static final Logger LOG = Logger.getLogger(ExternalMetadataWriter.class);
    /** The {@code eskind} that SVV_EXTERNAL_SCHEMAS gives a federated schema over Aurora or RDS PostgreSQL. */
    private static final int POSTGRES_SCHEMA_KIND = 3;
    /** The {@code eskind} that SVV_EXTERNAL_SCHEMAS gives a federated schema over a MySQL database. */
    private static final int MYSQL_SCHEMA_KIND = 8;
    /** The {@code eskind} that SVV_EXTERNAL_SCHEMAS gives a schema over an Amazon Kinesis data stream. */
    private static final int KINESIS_SCHEMA_KIND = 9;
    /** The {@code eskind} that SVV_EXTERNAL_SCHEMAS gives a schema over an Amazon MSK cluster. */
    private static final int MSK_SCHEMA_KIND = 10;
    private final ExternalGlueCatalog catalog;
    private final ObjectMapper objectMapper;

    @Inject
    public ExternalMetadataWriter(ExternalGlueCatalog catalog, ObjectMapper objectMapper) {
        this.catalog = catalog;
        this.objectMapper = objectMapper;
    }

    ExternalMetadataWriter(GlueService glueService, ObjectMapper objectMapper) {
        this(ExternalGlueCatalog.unchecked(glueService), objectMapper);
    }

    /** Lists what the schema's role may list, so the views show no table or partition it may not. */
    public void refresh(BackendSql backend, RedshiftRoleCaller caller, ExternalSchemaBinding binding) {
        List<Table> tables = catalog.listableTables(binding, caller);
        Map<String, List<Partition>> partitions = new LinkedHashMap<>();
        for (Table table : tables) {
            partitions.put(table.getName(), catalog.listablePartitions(binding, caller, table.getName()));
        }
        run(backend, refreshSql(binding, tables, partitions), false);
    }

    public void refreshKinesis(BackendSql backend, KinesisSchemaBinding binding) {
        run(backend, refreshKinesisSql(binding), false);
    }

    public void refreshMsk(BackendSql backend, MskSchemaBinding binding) {
        run(backend, refreshMskSql(binding), false);
    }

    record FederatedColumnMetadata(String columnName, String externalType, boolean nullable) { }

    record FederatedTableMetadata(String tableName, String tableType, List<FederatedColumnMetadata> columns) { }

    public void refreshFederated(BackendSql backend, FederatedSchemaBinding binding) {
        refreshFederated(backend, binding, List.of());
    }

    public void refreshFederated(BackendSql backend, FederatedSchemaBinding binding,
                                 List<FederatedTableMetadata> tables) {
        run(backend, refreshFederatedSql(binding, tables), false);
    }

    public void purge(BackendSql backend, String schemaName) {
        run(backend, purgeSql(schemaName), true);
    }

    String upsertMlModelSql(ModelBinding binding) {
        return "SELECT floci_internal.upsert_ml_model(" + literal(binding.schemaName()) + ", "
                + literal(binding.modelName()) + ", " + literal(binding.owner()) + ", 'Model is Ready', 'READY', 0)";
    }

    String deleteMlModelSql(String schemaName, String modelName) {
        return "SELECT floci_internal.delete_ml_model(" + literal(schemaName) + ", " + literal(modelName) + ")";
    }

    String deleteMlModelsInSchemaSql(String schemaName) {
        return "SELECT floci_internal.delete_ml_models_in_schema(" + literal(schemaName) + ")";
    }

    private void run(BackendSql backend, String sql, boolean tolerateMissingBootstrapTables) {
        try {
            backend.execute(sql);
        } catch (SpectrumReadException exception) {
            if (!tolerateMissingBootstrapTables || !"42P01".equals(exception.sqlState())) {
                throw exception;
            }
            LOG.warnv("Spectrum metadata tables are missing; restart the cluster to re-run the catalog bootstrap: {0}",
                    exception.getMessage());
        }
    }

    String purgeSql(String schemaName) {
        return "SELECT floci_internal.purge_external_schema(" + literal(schemaName) + ")";
    }

    /**
     * A schema over a Kinesis stream lists as kind 9 with no tables.
     */
    String refreshKinesisSql(KinesisSchemaBinding binding) {
        return refreshTablelessSql(binding.schemaName(), KINESIS_SCHEMA_KIND, "",
                Map.of("IAM_ROLE", binding.iamRoleArn()));
    }

    /**
     * A schema over an Amazon MSK cluster lists as kind 10 with no tables.
     */
    String refreshMskSql(MskSchemaBinding binding) {
        Map<String, Object> options = new LinkedHashMap<>();
        if (binding.iamRoleArn() != null) {
            options.put("IAM_ROLE", binding.iamRoleArn());
        }
        options.put("AUTHENTICATION", binding.authentication());
        options.put("CLUSTER_ARN", binding.clusterArn());
        return refreshTablelessSql(binding.schemaName(), MSK_SCHEMA_KIND, "", options);
    }

    /**
     * A federated schema lists as kind 3 (PostgreSQL) or 8 (MySQL), with the source database as its database
     * name. Its tables and columns are populated when introspected.
     */
    String refreshFederatedSql(FederatedSchemaBinding binding) {
        return refreshFederatedSql(binding, List.of());
    }

    String refreshFederatedSql(FederatedSchemaBinding binding, List<FederatedTableMetadata> tables) {
        Map<String, Object> options = new LinkedHashMap<>();
        if (binding.federatedSchema() != null) {
            options.put("SCHEMA", binding.federatedSchema());
        }
        options.put("URI", binding.uri());
        options.put("PORT", binding.port());
        options.put("IAM_ROLE", binding.iamRoleArn());
        options.put("SECRET_ARN", binding.secretArn());
        int kind = switch (binding.engine()) {
            case POSTGRES -> POSTGRES_SCHEMA_KIND;
            case MYSQL -> MYSQL_SCHEMA_KIND;
        };
        List<Map<String, Object>> tableRows = new ArrayList<>();
        List<Map<String, Object>> columnRows = new ArrayList<>();
        if (tables != null) {
            for (FederatedTableMetadata table : tables) {
                tableRows.add(row(
                        "tablename", table.tableName(),
                        "tabletype", table.tableType(),
                        "location", "",
                        "input_format", "",
                        "output_format", "",
                        "serialization_lib", "",
                        "serde_parameters", "{}",
                        "compressed", 0,
                        "parameters", "{}"));
                int number = 1;
                if (table.columns() != null) {
                    for (FederatedColumnMetadata column : table.columns()) {
                        columnRows.add(row(
                                "tablename", table.tableName(),
                                "columnname", column.columnName(),
                                "external_type", column.externalType(),
                                "columnnum", number++,
                                "part_key", 0,
                                "is_nullable", column.nullable() ? "true" : "false"));
                    }
                }
            }
        }
        Map<String, Object> payload = row(
                "eskind", kind,
                "databasename", binding.federatedDatabase(),
                "esoptions", json(options),
                "tables", tableRows,
                "columns", columnRows,
                "partitions", List.of());
        return "SELECT floci_internal.refresh_external_catalog(" + literal(binding.schemaName()) + ", "
                + literal(json(payload)) + "::jsonb)";
    }

    /**
     * An external schema whose tables are not listed. Streaming schemas have none to list, their streams or topics
     * being read only through a streaming materialized view, and Redshift documents no external database name for
     * them, so theirs is empty.
     */
    private String refreshTablelessSql(String schemaName, int kind, String databaseName, Map<String, ?> options) {
        Map<String, Object> payload = row(
                "eskind", kind,
                "databasename", databaseName,
                "esoptions", json(options),
                "tables", List.of(),
                "columns", List.of(),
                "partitions", List.of());
        return "SELECT floci_internal.refresh_external_catalog(" + literal(schemaName) + ", "
                + literal(json(payload)) + "::jsonb)";
    }

    private static Map<String, Object> dataCatalogOptions(ExternalSchemaBinding binding) {
        Map<String, Object> options = new LinkedHashMap<>();
        options.put("IAM_ROLE", binding.iamRoleArn());
        if (binding.catalogRoleArn() != null) {
            options.put("CATALOG_ROLE", binding.catalogRoleArn());
        }
        return options;
    }

    String refreshSql(ExternalSchemaBinding binding, List<Table> tables,
                      Map<String, List<Partition>> partitionsByTable) {
        List<Map<String, Object>> tableRows = new ArrayList<>();
        List<Map<String, Object>> columnRows = new ArrayList<>();
        List<Map<String, Object>> partitionRows = new ArrayList<>();
        for (Table table : tables) {
            StorageDescriptor descriptor = table.getStorageDescriptor();
            String serdeLibrary = serdeLibrary(descriptor);
            String serdeParameters = json(serdeParameters(descriptor));
            int compressed = descriptor != null && Boolean.TRUE.equals(descriptor.getCompressed()) ? 1 : 0;
            tableRows.add(row(
                    "tablename", table.getName(),
                    "tabletype", "VIRTUAL_VIEW".equals(table.getTableType()) ? "VIEW" : "TABLE",
                    "location", descriptor == null ? "" : descriptor.getLocation(),
                    "input_format", descriptor == null ? "" : descriptor.getInputFormat(),
                    "output_format", descriptor == null ? "" : descriptor.getOutputFormat(),
                    "serialization_lib", serdeLibrary,
                    "serde_parameters", serdeParameters,
                    "compressed", compressed,
                    "parameters", json(table.getParameters())));
            appendColumns(columnRows, table);
            List<Partition> partitions = partitionsByTable.get(table.getName());
            if (partitions != null) {
                for (Partition partition : partitions) {
                    appendPartition(partitionRows, table.getName(), partition, descriptor);
                }
            }
        }
        Map<String, Object> payload = row(
                "databasename", binding.glueDatabase(),
                "esoptions", json(dataCatalogOptions(binding)),
                "tables", tableRows,
                "columns", columnRows,
                "partitions", partitionRows);
        return "SELECT floci_internal.refresh_external_catalog(" + literal(binding.schemaName()) + ", "
                + literal(json(payload)) + "::jsonb)";
    }

    private static void appendColumns(List<Map<String, Object>> rows, Table table) {
        StorageDescriptor descriptor = table.getStorageDescriptor();
        List<Column> dataColumns = descriptor == null || descriptor.getColumns() == null
                ? List.of() : descriptor.getColumns();
        List<Column> partitionKeys = table.getPartitionKeys() == null ? List.of() : table.getPartitionKeys();
        int number = 1;
        for (Column column : dataColumns) {
            appendColumn(rows, table.getName(), column, number++, 0);
        }
        int partitionOrder = 1;
        for (Column column : partitionKeys) {
            appendColumn(rows, table.getName(), column, number++, partitionOrder++);
        }
    }

    private static void appendColumn(List<Map<String, Object>> rows, String tableName, Column column,
                                     int columnNumber, int partitionOrder) {
        rows.add(row("tablename", tableName,
                "columnname", column.getName(),
                "external_type", column.getType(),
                "columnnum", columnNumber,
                "part_key", partitionOrder,
                "is_nullable", "true"));
    }

    private void appendPartition(List<Map<String, Object>> rows, String tableName, Partition partition,
                                 StorageDescriptor tableDescriptor) {
        StorageDescriptor descriptor = partition.getStorageDescriptor();
        String values = jsonValues(partition.getValues());
        String serializationLibrary = serdeLibrary(descriptor);
        if (serializationLibrary.isBlank()) {
            serializationLibrary = serdeLibrary(tableDescriptor);
        }
        Map<String, String> parameters = serdeParameters(descriptor);
        if (parameters == null) {
            parameters = serdeParameters(tableDescriptor);
        }
        Boolean compressedValue = descriptor == null ? null : descriptor.getCompressed();
        if (compressedValue == null && tableDescriptor != null) {
            compressedValue = tableDescriptor.getCompressed();
        }
        rows.add(row("tablename", tableName,
                "values", values,
                "location", descriptor == null ? "" : descriptor.getLocation(),
                "input_format", descriptor == null ? "" : descriptor.getInputFormat(),
                "output_format", descriptor == null ? "" : descriptor.getOutputFormat(),
                "serialization_lib", serializationLibrary,
                "serde_parameters", json(parameters),
                "compressed", Boolean.TRUE.equals(compressedValue) ? 1 : 0,
                "parameters", json(partition.getParameters())));
    }

    private static String serdeLibrary(StorageDescriptor descriptor) {
        return descriptor == null || descriptor.getSerdeInfo() == null
                || descriptor.getSerdeInfo().getSerializationLibrary() == null
                ? "" : descriptor.getSerdeInfo().getSerializationLibrary();
    }

    private static Map<String, String> serdeParameters(StorageDescriptor descriptor) {
        return descriptor == null || descriptor.getSerdeInfo() == null
                ? null : descriptor.getSerdeInfo().getParameters();
    }

    private String json(Object value) {
        try {
            return objectMapper.writeValueAsString(value == null ? new LinkedHashMap<>() : value);
        } catch (JacksonException exception) {
            throw new IllegalStateException("Unable to serialize external table metadata", exception);
        }
    }

    private String jsonValues(List<String> values) {
        try {
            return objectMapper.writeValueAsString(values == null ? List.of() : values);
        } catch (JacksonException exception) {
            throw new IllegalStateException("Unable to serialize external partition values", exception);
        }
    }

    private static String literal(String value) {
        return PostgresWire.quoteLiteral(value == null ? "" : value);
    }

    private static Map<String, Object> row(Object... values) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (int index = 0; index < values.length; index += 2) {
            result.put((String) values[index], values[index + 1]);
        }
        return result;
    }
}
