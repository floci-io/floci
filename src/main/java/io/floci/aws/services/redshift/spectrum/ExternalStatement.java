package io.floci.aws.services.redshift.spectrum;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public sealed interface ExternalStatement permits ExternalStatement.CreateSchema, ExternalStatement.CreateKinesisSchema,
        ExternalStatement.CreateMskSchema, ExternalStatement.CreateFederatedSchema, ExternalStatement.CreateTable,
        ExternalStatement.AddPartitions,
        ExternalStatement.DropSchema, ExternalStatement.DropTable, ExternalStatement.CreateStreamingView,
        ExternalStatement.RefreshView, ExternalStatement.DropView, ExternalStatement.CreateFunction,
        ExternalStatement.DropFunction, ExternalStatement.CreateIntegrationDatabase, ExternalStatement.RenameDatabase,
        ExternalStatement.CreateModel, ExternalStatement.DropModel, ExternalStatement.ShowModel {
    /** Read-only copy that keeps statement order, so Glue payloads are stable across runs. */
    private static <V> Map<String, V> ordered(Map<String, V> source) {
        return Collections.unmodifiableMap(new LinkedHashMap<>(source));
    }

    record ColumnDefinition(String name, String type) { }
    enum TableFormat { PARQUET, TEXTFILE, JSON }
    record PartitionSpec(Map<String, String> values, String location) {
        public PartitionSpec { values = ordered(values); }
    }
    /** {@code catalogRoleArn} is null when the statement has no {@code CATALOG_ROLE}, which leaves it to {@code iamRoleArn}. */
    record CreateSchema(String schemaName, String glueDatabase, String iamRoleArn, String catalogRoleArn,
                          boolean createDatabaseIfNotExists, boolean ifNotExists) implements ExternalStatement { }
    /** {@code region} is null when the statement names none, which leaves the cluster's own Region. */
    record CreateKinesisSchema(String schemaName, String region, String iamRoleArn,
                               boolean ifNotExists) implements ExternalStatement { }
    /** {@code iamRoleArn} is null when a statement with {@code AUTHENTICATION none} names no role. */
    record CreateMskSchema(String schemaName, String iamRoleArn, String authentication,
                           String clusterArn, boolean ifNotExists) implements ExternalStatement { }
    /**
     * {@code CREATE EXTERNAL SCHEMA ... FROM POSTGRES | MYSQL}, with the defaults already applied: {@code port} is
     * the engine's own when the statement names none, and {@code federatedSchema} is {@code public} on PostgreSQL
     * and null on MySQL.
     */
    record CreateFederatedSchema(String schemaName, FederatedEngine engine, String database, String federatedSchema,
                                 String uri, int port, String iamRoleArn, String secretArn,
                                 boolean ifNotExists) implements ExternalStatement { }
    record CreateTable(String schemaName, String tableName, List<ColumnDefinition> columns,
                       List<ColumnDefinition> partitionColumns, TableFormat format, String location,
                       String delimiter, String serde, Map<String, String> properties,
                       Map<String, String> serdeProperties) implements ExternalStatement {
        public CreateTable {
            columns = List.copyOf(columns);
            partitionColumns = List.copyOf(partitionColumns);
            properties = ordered(properties);
            serdeProperties = ordered(serdeProperties);
        }

        public CreateTable(String schemaName, String tableName, List<ColumnDefinition> columns,
                           List<ColumnDefinition> partitionColumns, TableFormat format, String location,
                           String delimiter, String serde, Map<String, String> properties) {
            this(schemaName, tableName, columns, partitionColumns, format, location, delimiter, serde, properties, Map.of());
        }
    }
    record AddPartitions(String schemaName, String tableName, boolean ifNotExists,
                         List<PartitionSpec> partitions) implements ExternalStatement {
        public AddPartitions { partitions = List.copyOf(partitions); }
    }
    /** {@code cascade} is true only when the statement said CASCADE; RESTRICT is the default, as in PostgreSQL and Redshift. */
    record DropSchema(String schemaName, boolean ifExists, boolean cascade) implements ExternalStatement { }
    record DropTable(String schemaName, String tableName, boolean ifExists, boolean cascade) implements ExternalStatement { }
    /**
     * {@code CREATE MATERIALIZED VIEW ... AS SELECT ...}; whether it reads a stream is for the schema bindings to
     * say. {@code viewSchema} is null when the name is unqualified. {@code select} is the query as written.
     */
    record CreateStreamingView(String viewSchema, String viewName, boolean autoRefresh,
                               String select) implements ExternalStatement { }
    record RefreshView(String viewSchema, String viewName) implements ExternalStatement { }
    record DropView(String viewSchema, String viewName, boolean ifExists, boolean cascade) implements ExternalStatement { }
    /**
     * {@code CREATE [OR REPLACE] EXTERNAL FUNCTION}. {@code schemaName} is null when the name is unqualified, and
     * {@code argumentTypes} are the canonical base type names, which is what identifies an overload.
     * {@code returnType} keeps its length or precision, and {@code volatility} is {@code STABLE} or {@code VOLATILE}.
     */
    record CreateFunction(String schemaName, String functionName, List<String> argumentTypes, String returnType,
                          String volatility, String lambdaFunction, String iamRoleArn, long retryTimeoutMillis,
                          int maxBatchRows, long maxBatchSizeBytes, boolean orReplace) implements ExternalStatement {
        public CreateFunction { argumentTypes = List.copyOf(argumentTypes); }
    }
    record DropFunction(String schemaName, String functionName, List<String> argumentTypes, boolean ifExists,
                        boolean cascade) implements ExternalStatement {
        public DropFunction { argumentTypes = List.copyOf(argumentTypes); }
    }
    /**
     * {@code CREATE DATABASE <name> FROM INTEGRATION '<id>' [DATABASE <source>]}. {@code sourceDatabase} is null
     * when the statement names none; the {@code SET} and {@code WITH} options are accepted and not kept.
     */
    record CreateIntegrationDatabase(String databaseName, String integrationId,
                                     String sourceDatabase) implements ExternalStatement { }
    /** {@code ALTER DATABASE <from> RENAME TO <to>}: the bindings of the database's external schemas follow it. */
    record RenameDatabase(String from, String to) implements ExternalStatement { }
    /**
     * {@code CREATE MODEL ... FUNCTION ... RETURNS ... SAGEMAKER '...' [: '...'] IAM_ROLE { default | '...' }
     * [SETTINGS (MAX_BATCH_ROWS n)]}. {@code schemaName} is null when the model name is unqualified.
     * {@code endpointModelName} is null for a single-model endpoint.
     * {@code iamRoleArn} is null when {@code defaultIamRole} is true.
     */
    record CreateModel(String schemaName, String modelName, String functionName, List<String> argumentTypes,
                       String returnType, String endpointName, String endpointModelName, String iamRoleArn,
                       boolean defaultIamRole, int maxBatchRows, boolean maxBatchRowsSpecified)
            implements ExternalStatement {
        public CreateModel {
            argumentTypes = List.copyOf(argumentTypes);
        }
    }
    record DropModel(String schemaName, String modelName, boolean ifExists) implements ExternalStatement { }
    /** {@code SHOW MODEL ALL} when {@code all} is true, else {@code SHOW MODEL [schema.]model_name}. */
    record ShowModel(boolean all, String schemaName, String modelName) implements ExternalStatement { }
}
