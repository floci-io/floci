package io.floci.aws.services.redshift.spectrum;

import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.util.List;
import java.util.Map;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertThrows;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class ExternalStatementParserTest {
    private final ExternalStatementParser parser = new ExternalStatementParser();

    @Test
    void parsesCreateExternalSchema() {
        ExternalStatement.CreateSchema schema = (ExternalStatement.CreateSchema) parser.parse(
                "CREATE EXTERNAL SCHEMA Analytics FROM DATA CATALOG DATABASE 'lake' REGION 'us-east-1' IAM_ROLE 'arn:aws:iam::000000000000:role/R' CREATE EXTERNAL DATABASE IF NOT EXISTS").orElseThrow();
        assertThat(schema.schemaName(), equalTo("analytics"));
        assertThat(schema.glueDatabase(), equalTo("lake"));
        assertThat(schema.createDatabaseIfNotExists(), equalTo(true));
    }

    @Test
    void parsesCreateExternalSchemaFromKinesis() {
        ExternalStatement.CreateKinesisSchema schema = (ExternalStatement.CreateKinesisSchema) parser.parse(
                "CREATE EXTERNAL SCHEMA Kds FROM KINESIS IAM_ROLE 'arn:aws:iam::000000000000:role/R';").orElseThrow();
        assertThat(schema.schemaName(), equalTo("kds"));
        assertThat(schema.iamRoleArn(), equalTo("arn:aws:iam::000000000000:role/R"));
        assertThat(schema.region(), nullValue());
        assertThat(schema.ifNotExists(), equalTo(false));
    }

    @Test
    void parsesKinesisSchemaWithRegionAndIfNotExists() {
        ExternalStatement.CreateKinesisSchema schema = (ExternalStatement.CreateKinesisSchema) parser.parse(
                "create external schema if not exists \"Kds\"\nfrom kinesis\nregion 'us-west-2'\n"
                        + "iam_role 'arn:aws:iam::000000000000:role/R'").orElseThrow();
        assertThat(schema.schemaName(), equalTo("Kds"));
        assertThat(schema.region(), equalTo("us-west-2"));
        assertThat(schema.ifNotExists(), equalTo(true));
    }

    @Test
    void rejectsTheDefaultRoleOfAKinesisSchema() {
        SpectrumSqlException error = assertThrows(SpectrumSqlException.class,
                () -> parser.parse("CREATE EXTERNAL SCHEMA kds FROM KINESIS IAM_ROLE default"));
        assertThat(error.sqlState(), equalTo("0A000"));
    }

    @Test
    void rejectsAKinesisSchemaWithoutAQuotedRole() {
        SpectrumSqlException error = assertThrows(SpectrumSqlException.class,
                () -> parser.parse("CREATE EXTERNAL SCHEMA kds FROM KINESIS IAM_ROLE arn:aws:iam::000000000000:role/R"));
        assertThat(error.sqlState(), equalTo("42601"));
    }

    @Test
    void doesNotTreatAKinesisSchemaAsADataCatalogSchema() {
        assertThat(parser.parse("CREATE EXTERNAL SCHEMA kds FROM KINESIS IAM_ROLE 'arn:aws:iam::000000000000:role/R'")
                .orElseThrow() instanceof ExternalStatement.CreateSchema, equalTo(false));
    }

    @Test
    void parsesCreateExternalSchemaFromMsk() {
        String clusterArn = "arn:aws:kafka:us-east-1:000000000000:cluster/orders/abc-123";
        ExternalStatement.CreateMskSchema schema = (ExternalStatement.CreateMskSchema) parser.parse(
                "CREATE EXTERNAL SCHEMA Msk FROM MSK IAM_ROLE 'arn:aws:iam::000000000000:role/R' "
                        + "AUTHENTICATION iam CLUSTER_ARN '" + clusterArn + "';").orElseThrow();
        assertThat(schema.schemaName(), equalTo("msk"));
        assertThat(schema.iamRoleArn(), equalTo("arn:aws:iam::000000000000:role/R"));
        assertThat(schema.authentication(), equalTo("IAM"));
        assertThat(schema.clusterArn(), equalTo(clusterArn));
        assertThat(schema.ifNotExists(), equalTo(false));
    }

    @Test
    void parsesMskSchemaWithIfNotExistsAuthNoneAndReorderedClauses() {
        String clusterArn = "arn:aws-us-gov:kafka:us-gov-west-1:000000000000:cluster/orders/abc-123";
        ExternalStatement.CreateMskSchema schema = (ExternalStatement.CreateMskSchema) parser.parse(
                "create external schema if not exists \"Msk\"\nfrom msk\n"
                        + "cluster_arn '" + clusterArn + "'\n"
                        + "authentication none\n"
                        + "iam_role 'arn:aws-us-gov:iam::000000000000:role/R'").orElseThrow();
        assertThat(schema.schemaName(), equalTo("Msk"));
        assertThat(schema.authentication(), equalTo("NONE"));
        assertThat(schema.clusterArn(), equalTo(clusterArn));
        assertThat(schema.ifNotExists(), equalTo(true));
    }

    @Test
    void parsesMskSchemaWithCommentsAndEscapedQuotes() {
        ExternalStatement.CreateMskSchema schema = (ExternalStatement.CreateMskSchema) parser.parse(
                "-- leading comment\nCREATE EXTERNAL SCHEMA msk FROM MSK /* inline */\n"
                        + "IAM_ROLE 'arn:aws-us-gov:iam::000000000000:role/O''Brien'\n"
                        + "AUTHENTICATION IAM\n"
                        + "CLUSTER_ARN 'arn:aws-us-gov:kafka:us-gov-west-1:000000000000:cluster/c''1/1' /* tail */;")
                .orElseThrow();
        assertThat(schema.iamRoleArn(), equalTo("arn:aws-us-gov:iam::000000000000:role/O'Brien"));
        assertThat(schema.clusterArn(), equalTo("arn:aws-us-gov:kafka:us-gov-west-1:000000000000:cluster/c'1/1"));
    }

    @Test
    void rejectsUnsupportedMskClausesAndOptions() {
        String role = "'arn:aws:iam::000000000000:role/R'";
        String cluster = "'arn:aws:kafka:us-east-1:000000000000:cluster/c/1'";
        for (String sql : List.of(
                "CREATE EXTERNAL SCHEMA msk FROM MSK IAM_ROLE default AUTHENTICATION iam CLUSTER_ARN " + cluster,
                "CREATE EXTERNAL SCHEMA msk FROM MSK IAM_ROLE " + role + " AUTHENTICATION mtls CLUSTER_ARN " + cluster,
                "CREATE EXTERNAL SCHEMA msk FROM MSK IAM_ROLE " + role + " AUTHENTICATION iam URI 'localhost:9092'",
                "CREATE EXTERNAL SCHEMA msk FROM MSK IAM_ROLE " + role + " AUTHENTICATION iam AUTHENTICATION_ARN 'arn:aws:acm:us-east-1:000000000000:certificate/1' CLUSTER_ARN " + cluster,
                "CREATE EXTERNAL SCHEMA msk FROM MSK IAM_ROLE " + role + " AUTHENTICATION iam SECRET_ARN 'arn:aws:secretsmanager:us-east-1:000000000000:secret:s' CLUSTER_ARN " + cluster,
                "CREATE EXTERNAL SCHEMA kfk FROM KAFKA IAM_ROLE " + role + " AUTHENTICATION none URI 'localhost:9092'")) {
            SpectrumSqlException error = assertThrows(SpectrumSqlException.class, () -> parser.parse(sql));
            assertThat(sql, error.sqlState(), equalTo("0A000"));
        }
    }

    @Test
    void rejectsMalformedOrIncompleteMskSchemas() {
        String role = "'arn:aws:iam::000000000000:role/R'";
        String cluster = "'arn:aws:kafka:us-east-1:000000000000:cluster/c/1'";
        for (String sql : List.of(
                "CREATE EXTERNAL SCHEMA msk FROM MSK IAM_ROLE " + role + " AUTHENTICATION iam",
                "CREATE EXTERNAL SCHEMA msk FROM MSK IAM_ROLE " + role + " CLUSTER_ARN " + cluster,
                "CREATE EXTERNAL SCHEMA msk FROM MSK AUTHENTICATION iam CLUSTER_ARN " + cluster,
                "CREATE EXTERNAL SCHEMA msk FROM MSK IAM_ROLE '' AUTHENTICATION iam CLUSTER_ARN " + cluster,
                "CREATE EXTERNAL SCHEMA msk FROM MSK IAM_ROLE " + role + " AUTHENTICATION iam CLUSTER_ARN ''",
                "CREATE EXTERNAL SCHEMA msk FROM MSK IAM_ROLE " + role + " AUTHENTICATION iam CLUSTER_ARN",
                "CREATE EXTERNAL SCHEMA msk FROM MSK IAM_ROLE " + role + " AUTHENTICATION iam CLUSTER_ARN unquoted",
                "CREATE EXTERNAL SCHEMA msk FROM MSK PARTITION 'aws' IAM_ROLE " + role + " AUTHENTICATION iam CLUSTER_ARN " + cluster,
                "CREATE EXTERNAL SCHEMA msk FROM MSK IAM_ROLE " + role + " AUTHENTICATION scram CLUSTER_ARN " + cluster,
                "CREATE EXTERNAL SCHEMA msk FROM MSK IAM_ROLE " + role + " AUTHENTICATION iam AUTHENTICATION none CLUSTER_ARN " + cluster,
                "CREATE EXTERNAL SCHEMA msk FROM MSK IAM_ROLE " + role + " IAM_ROLE " + role + " AUTHENTICATION iam CLUSTER_ARN " + cluster,
                "CREATE EXTERNAL SCHEMA msk FROM MSK IAM_ROLE " + role + " AUTHENTICATION iam CLUSTER_ARN " + cluster + " CLUSTER_ARN " + cluster,
                "CREATE EXTERNAL SCHEMA msk FROM MSK IAM_ROLE " + role + " AUTHENTICATION iam CLUSTER_ARN " + cluster + " EXTRA 'x'",
                "CREATE EXTERNAL SCHEMA msk FROM MSK IAM_ROLE " + role + " AUTHENTICATION iam CLUSTER_ARN " + cluster + " URI2 'x'",
                "CREATE EXTERNAL SCHEMA msk FROM MSK IAM_ROLE " + role + " AUTHENTICATION iam CLUSTER_ARN " + cluster + " URI=localhost:9092",
                "CREATE EXTERNAL SCHEMA msk FROM MSK IAM_ROLE2 " + role + " AUTHENTICATION iam CLUSTER_ARN " + cluster,
                "CREATE EXTERNAL SCHEMA msk FROM MSK IAM_ROLE " + role + " AUTHENTICATION iam CLUSTER_ARN " + cluster + "; DROP TABLE x",
                "CREATE EXTERNAL SCHEMA msk FROM MSK IAM_ROLE " + role + " AUTHENTICATION iam CLUSTER_ARN 'unterminated")) {
            SpectrumSqlException error = assertThrows(SpectrumSqlException.class, () -> parser.parse(sql));
            assertThat(sql, error.sqlState(), equalTo("42601"));
        }
    }

    @Test
    void parsesCreateTableWithNestedTypesAndFormat() {
        ExternalStatement.CreateTable table = (ExternalStatement.CreateTable) parser.parse(
                "CREATE EXTERNAL TABLE analytics.events (id BIGINT, tags array<string>) STORED AS PARQUET LOCATION 's3://bucket/events/'").orElseThrow();
        assertThat(table.format(), equalTo(ExternalStatement.TableFormat.PARQUET));
        assertThat(table.columns().get(1).type(), equalTo("array<string>"));
    }

    @Test
    void parsesPartitionColumnsWhoseTypesContainParentheses() {
        ExternalStatement.CreateTable table = (ExternalStatement.CreateTable) parser.parse(
                "CREATE EXTERNAL TABLE analytics.events (id BIGINT) PARTITIONED BY (price decimal(10,2), day string) "
                        + "STORED AS PARQUET LOCATION 's3://bucket/events/'").orElseThrow();
        assertThat(table.partitionColumns().size(), equalTo(2));
        assertThat(table.partitionColumns().get(0).type(), equalTo("decimal(10,2)"));
        assertThat(table.partitionColumns().get(1).name(), equalTo("day"));
    }

    @Test
    void parsesSerdePropertiesOfAnOpenCsvTable() {
        ExternalStatement.CreateTable table = (ExternalStatement.CreateTable) parser.parse(
                "CREATE EXTERNAL TABLE analytics.events (id INT, note VARCHAR(20)) "
                        + "ROW FORMAT SERDE 'org.apache.hadoop.hive.serde2.OpenCSVSerde' "
                        + "WITH SERDEPROPERTIES ('separatorChar'='|', 'quoteChar'='\"') "
                        + "STORED AS TEXTFILE LOCATION 's3://bucket/events/'").orElseThrow();
        assertThat(table.serde(), equalTo("org.apache.hadoop.hive.serde2.OpenCSVSerde"));
        assertThat(table.serdeProperties().get("separatorChar"), equalTo("|"));
        assertThat(table.serdeProperties().get("quoteChar"), equalTo("\""));
    }

    @Test
    void parsesSerdePropertyValuesThatContainClosingParentheses() {
        ExternalStatement.CreateTable table = (ExternalStatement.CreateTable) parser.parse(
                "CREATE EXTERNAL TABLE analytics.events (id INT) "
                        + "ROW FORMAT SERDE 'org.apache.hadoop.hive.serde2.OpenCSVSerde' "
                        + "WITH SERDEPROPERTIES ('separatorChar'=')', 'quoteChar'='(') "
                        + "STORED AS TEXTFILE LOCATION 's3://bucket/events/'").orElseThrow();

        assertThat(table.serdeProperties().get("separatorChar"), equalTo(")"));
        assertThat(table.serdeProperties().get("quoteChar"), equalTo("("));
    }

    @Test
    void parsesColumnNamesContainingCommasWhenQuoted() {
        ExternalStatement.CreateTable table = (ExternalStatement.CreateTable) parser.parse(
                "CREATE EXTERNAL TABLE analytics.events (\"event,id\" VARCHAR, amount DECIMAL(10,2)) "
                        + "STORED AS PARQUET LOCATION 's3://bucket/events/'").orElseThrow();

        assertThat(table.columns().stream().map(ExternalStatement.ColumnDefinition::name).toList(),
                equalTo(List.of("event,id", "amount")));
    }

    @Test
    void parsesQuotedColumnNamesContainingSpaces() {
        ExternalStatement.CreateTable table = (ExternalStatement.CreateTable) parser.parse(
                "CREATE EXTERNAL TABLE analytics.events (\"event name\" VARCHAR(20), amount DECIMAL(10,2)) "
                        + "STORED AS PARQUET LOCATION 's3://bucket/events/'").orElseThrow();

        assertThat(table.columns().stream().map(ExternalStatement.ColumnDefinition::name).toList(),
                equalTo(List.of("event name", "amount")));
        assertThat(table.columns().get(0).type(), equalTo("varchar(20)"));
    }

    @Test
    void parsesCreateTableWithCharacterAndVarbyteColumns() {
        ExternalStatement.CreateTable table = (ExternalStatement.CreateTable) parser.parse(
                "CREATE EXTERNAL TABLE analytics.events (code CHARACTER(10), payload VARBYTE, memo CHARACTER) "
                        + "STORED AS PARQUET LOCATION 's3://bucket/events/'").orElseThrow();
        assertThat(table.columns().get(0).name(), equalTo("code"));
        assertThat(table.columns().get(0).type(), equalTo("char(10)"));
        assertThat(table.columns().get(1).name(), equalTo("payload"));
        assertThat(table.columns().get(1).type(), equalTo("binary"));
        assertThat(table.columns().get(2).name(), equalTo("memo"));
        assertThat(table.columns().get(2).type(), equalTo("char(1)"));
    }

    @Test
    void defaultsUnsizedCharacterVaryingColumnsToRedshiftLength() {
        ExternalStatement.CreateTable table = (ExternalStatement.CreateTable) parser.parse(
                "CREATE EXTERNAL TABLE analytics.events (memo CHARACTER VARYING) "
                        + "STORED AS PARQUET LOCATION 's3://bucket/events/'").orElseThrow();

        assertThat(table.columns().get(0).type(), equalTo("varchar(256)"));
    }

    @Test
    void createDatabaseOptionSurvivesLineBreaksAndExtraWhitespace() {
        ExternalStatement.CreateSchema schema = (ExternalStatement.CreateSchema) parser.parse(
                "CREATE EXTERNAL SCHEMA a FROM DATA CATALOG DATABASE 'lake' IAM_ROLE 'arn:aws:iam::000000000000:role/R'\n"
                        + "CREATE   EXTERNAL\n DATABASE IF NOT   EXISTS").orElseThrow();
        assertThat(schema.createDatabaseIfNotExists(), equalTo(true));
    }

    @Test
    void parsesCreateExternalSchemaFromPostgres() {
        ExternalStatement.CreateFederatedSchema schema = (ExternalStatement.CreateFederatedSchema) parser.parse(
                "CREATE EXTERNAL SCHEMA Apg FROM POSTGRES DATABASE 'orders' SCHEMA 'sales' "
                        + "URI 'db.cluster-abc.us-east-1.rds.amazonaws.com' PORT 5433 "
                        + "IAM_ROLE 'arn:aws:iam::000000000000:role/R' "
                        + "SECRET_ARN 'arn:aws:secretsmanager:us-east-1:000000000000:secret:pg-AbCdEf';").orElseThrow();
        assertThat(schema.schemaName(), equalTo("apg"));
        assertThat(schema.engine(), equalTo(FederatedEngine.POSTGRES));
        assertThat(schema.database(), equalTo("orders"));
        assertThat(schema.federatedSchema(), equalTo("sales"));
        assertThat(schema.uri(), equalTo("db.cluster-abc.us-east-1.rds.amazonaws.com"));
        assertThat(schema.port(), equalTo(5433));
        assertThat(schema.iamRoleArn(), equalTo("arn:aws:iam::000000000000:role/R"));
        assertThat(schema.secretArn(), equalTo("arn:aws:secretsmanager:us-east-1:000000000000:secret:pg-AbCdEf"));
        assertThat(schema.ifNotExists(), equalTo(false));
    }

    @Test
    void defaultsThePostgresSchemaAndPort() {
        ExternalStatement.CreateFederatedSchema schema = (ExternalStatement.CreateFederatedSchema) parser.parse(
                "create external schema if not exists \"Apg\"\nfrom postgres\n"
                        + "database 'orders' uri 'localhost'\n"
                        + "iam_role 'arn:aws:iam::000000000000:role/R' "
                        + "secret_arn 'arn:aws:secretsmanager:us-east-1:000000000000:secret:s'")
                .orElseThrow();
        assertThat(schema.schemaName(), equalTo("Apg"));
        assertThat(schema.federatedSchema(), equalTo("public"));
        assertThat(schema.port(), equalTo(5432));
        assertThat(schema.ifNotExists(), equalTo(true));
    }

    @Test
    void parsesCreateExternalSchemaFromMysqlWithItsDefaultPort() {
        ExternalStatement.CreateFederatedSchema schema = (ExternalStatement.CreateFederatedSchema) parser.parse(
                "-- leading comment\nCREATE EXTERNAL SCHEMA ams FROM MYSQL /* inline */ DATABASE 'shop' "
                        + "URI 'mysql.cluster-abc.us-east-1.rds.amazonaws.com' "
                        + "IAM_ROLE 'arn:aws:iam::000000000000:role/O''Brien' "
                        + "SECRET_ARN 'arn:aws:secretsmanager:us-east-1:000000000000:secret:my'").orElseThrow();
        assertThat(schema.engine(), equalTo(FederatedEngine.MYSQL));
        assertThat(schema.database(), equalTo("shop"));
        assertThat(schema.federatedSchema(), nullValue());
        assertThat(schema.port(), equalTo(3306));
        assertThat(schema.iamRoleArn(), equalTo("arn:aws:iam::000000000000:role/O'Brien"));
    }

    @Test
    void acceptsASecretArnOfAnyPartition() {
        ExternalStatement.CreateFederatedSchema schema = (ExternalStatement.CreateFederatedSchema) parser.parse(
                "CREATE EXTERNAL SCHEMA apg FROM POSTGRES DATABASE 'orders' URI 'localhost' "
                        + "IAM_ROLE 'arn:aws-us-gov:iam::000000000000:role/R' "
                        + "SECRET_ARN 'arn:aws-us-gov:secretsmanager:us-gov-west-1:000000000000:secret:pg-AbCdEf'")
                .orElseThrow();
        assertThat(schema.secretArn(), equalTo("arn:aws-us-gov:secretsmanager:us-gov-west-1:000000000000:secret:pg-AbCdEf"));
    }

    @Test
    void parsesTheRenameOfADatabase() {
        assertThat(parser.parse("ALTER DATABASE Dev RENAME TO \"Dw\";").orElseThrow(),
                equalTo(new ExternalStatement.RenameDatabase("dev", "Dw")));
        assertThat(parser.parse("ALTER DATABASE dev OWNER TO bob").isPresent(), equalTo(false));
    }

    @Test
    void rejectsTheDefaultRoleOfAFederatedSchema() {
        SpectrumSqlException error = assertThrows(SpectrumSqlException.class, () -> parser.parse(
                "CREATE EXTERNAL SCHEMA apg FROM POSTGRES DATABASE 'orders' URI 'localhost' IAM_ROLE default "
                        + "SECRET_ARN 'arn:aws:secretsmanager:us-east-1:000000000000:secret:s'"));
        assertThat(error.sqlState(), equalTo("0A000"));
    }

    @Test
    void rejectsMalformedOrIncompleteFederatedSchemas() {
        String role = " IAM_ROLE 'arn:aws:iam::000000000000:role/R'";
        String secret = " SECRET_ARN 'arn:aws:secretsmanager:us-east-1:000000000000:secret:s'";
        String pg = "CREATE EXTERNAL SCHEMA apg FROM POSTGRES";
        String my = "CREATE EXTERNAL SCHEMA ams FROM MYSQL";
        for (String sql : List.of(
                pg + " URI 'localhost'" + role + secret,
                pg + " DATABASE 'orders'" + role + secret,
                pg + " DATABASE 'orders' URI 'localhost'" + secret,
                pg + " DATABASE 'orders' URI 'localhost'" + role,
                pg + " DATABASE orders URI 'localhost'" + role + secret,
                pg + " DATABASE '' URI 'localhost'" + role + secret,
                pg + " DATABASE 'orders' URI localhost" + role + secret,
                pg + " DATABASE 'orders' SCHEMA sales URI 'localhost'" + role + secret,
                pg + " DATABASE 'orders' URI 'localhost' PORT '5432'" + role + secret,
                pg + " DATABASE 'orders' URI 'localhost' PORT 0" + role + secret,
                pg + " DATABASE 'orders' URI 'localhost' PORT 65536" + role + secret,
                pg + " DATABASE 'orders' URI 'localhost' PORT",
                pg + " DATABASE 'orders' URI 'localhost' SECRET_ARN unquoted" + role,
                pg + " DATABASE 'orders' DATABASE 'other' URI 'localhost'" + role + secret,
                pg + " DATABASE 'orders' URI 'localhost'" + role + secret + secret,
                pg + " DATABASE 'orders' URI 'localhost'" + role + secret + " CLUSTER_ARN 'x'",
                pg + " DATABASE 'orders' URI 'localhost'" + role + secret + "; DROP TABLE x",
                pg + " DATABASE 'orders' URI 'localhost'" + role + secret + " SCHEMA 'unterminated",
                pg + " DATABASE 'orders' URI 'localhost'" + role + " SECRET_ARN 'not-an-arn'",
                pg + " DATABASE 'orders' URI 'localhost'" + role
                        + " SECRET_ARN 'arn:aws:kms:us-east-1:000000000000:key/1234'",
                pg + " DATABASE 'orders' URI 'localhost'" + role
                        + " SECRET_ARN 'arn:aws:secretsmanager:us-east-1:000000000000:secret:'",
                my + " DATABASE 'shop' SCHEMA 'sales' URI 'localhost'" + role + secret)) {
            SpectrumSqlException error = assertThrows(SpectrumSqlException.class, () -> parser.parse(sql));
            assertThat(sql, error.sqlState(), equalTo("42601"));
        }
    }

    @Test
    void otherCreateExternalStatementsAreReportedAsUnsupported() {
        SpectrumSqlException error = assertThrows(SpectrumSqlException.class,
                () -> parser.parse("CREATE EXTERNAL MODEL m FROM 's3://bucket/model'"));
        assertThat(error.sqlState(), equalTo("0A000"));
        assertThat(error.getMessage().contains("unsupported"), equalTo(true));
    }

    @Test
    void parsesMultiplePartitionClausesAndPreservesQuotedNames() {
        ExternalStatement.AddPartitions add = (ExternalStatement.AddPartitions) parser.parse(
                "ALTER TABLE \"Mixed\".\"Events\" ADD IF NOT EXISTS "
                        + "PARTITION (dt='2024-01-01', region='eu') LOCATION 's3://b/one/' "
                        + "PARTITION (dt='2024-01-02', region='eu') LOCATION 's3://b/two/'").orElseThrow();
        assertThat(add.schemaName(), equalTo("Mixed"));
        assertThat(add.tableName(), equalTo("Events"));
        assertThat(add.ifNotExists(), equalTo(true));
        assertThat(add.partitions().size(), equalTo(2));
        assertThat(add.partitions().get(1).values().get("dt"), equalTo("2024-01-02"));
    }

    @Test
    void rejectsUnsupportedRoleDefaultAndNonS3Location() {
        SpectrumSqlException role = assertThrows(SpectrumSqlException.class,
                () -> parser.parse("CREATE EXTERNAL SCHEMA a FROM DATA CATALOG DATABASE 'd' IAM_ROLE default"));
        assertThat(role.sqlState(), equalTo("0A000"));
        SpectrumSqlException location = assertThrows(SpectrumSqlException.class,
                () -> parser.parse("CREATE EXTERNAL TABLE a.t (id int) STORED AS PARQUET LOCATION 'http://b/x'"));
        assertThat(location.sqlState(), equalTo("22023"));
    }

    @Test
    void rejectsFormatsOutsideTheSupportedAthenaReadPlan() {
        SpectrumSqlException error = assertThrows(SpectrumSqlException.class, () -> parser.parse(
                "CREATE EXTERNAL TABLE analytics.events (id int) STORED AS ORC LOCATION 's3://bucket/events/'"));
        assertThat(error.sqlState(), equalTo("0A000"));
    }

    @Test
    void dropStatementsDefaultToRestrictAndOnlyCascadeWhenAsked() {
        assertThat(parser.parse("DROP SCHEMA analytics").orElseThrow(),
                equalTo(new ExternalStatement.DropSchema("analytics", false, false)));
        assertThat(parser.parse("DROP SCHEMA analytics RESTRICT").orElseThrow(),
                equalTo(new ExternalStatement.DropSchema("analytics", false, false)));
        assertThat(parser.parse("DROP SCHEMA IF EXISTS analytics CASCADE;").orElseThrow(),
                equalTo(new ExternalStatement.DropSchema("analytics", true, true)));
        assertThat(parser.parse("DROP TABLE analytics.events").orElseThrow(),
                equalTo(new ExternalStatement.DropTable("analytics", "events", false, false)));
        assertThat(parser.parse("DROP TABLE IF EXISTS analytics.events RESTRICT").orElseThrow(),
                equalTo(new ExternalStatement.DropTable("analytics", "events", true, false)));
        assertThat(parser.parse("drop table analytics.events cascade").orElseThrow(),
                equalTo(new ExternalStatement.DropTable("analytics", "events", false, true)));
    }

    @Test
    void parsesCreateExternalSchemaIfNotExists() {
        ExternalStatement.CreateSchema schema = (ExternalStatement.CreateSchema) parser.parse(
                "CREATE EXTERNAL SCHEMA IF NOT EXISTS Analytics FROM DATA CATALOG DATABASE 'lake' IAM_ROLE 'arn:aws:iam::000000000000:role/R'").orElseThrow();
        assertThat(schema.schemaName(), equalTo("analytics"));
        assertThat(schema.ifNotExists(), equalTo(true));
        ExternalStatement.CreateSchema plain = (ExternalStatement.CreateSchema) parser.parse(
                "CREATE EXTERNAL SCHEMA analytics FROM DATA CATALOG DATABASE 'lake' IAM_ROLE 'arn:aws:iam::000000000000:role/R'").orElseThrow();
        assertThat(plain.ifNotExists(), equalTo(false));
    }

    @Test
    void canonicalisesRedshiftTypeAliasesToHiveTypes() {
        ExternalStatement.CreateTable table = (ExternalStatement.CreateTable) parser.parse(
                "CREATE EXTERNAL TABLE analytics.events (a DOUBLE PRECISION, b int8, c float4, d bool, e character varying(10)) "
                        + "STORED AS PARQUET LOCATION 's3://bucket/events/'").orElseThrow();
        assertThat(table.columns().stream().map(ExternalStatement.ColumnDefinition::type).toList(),
                equalTo(List.of("double", "bigint", "float", "boolean", "varchar(10)")));
    }

    @Test
    void parsesTablePropertiesWithParenthesesAndEscapedQuotes() {
        ExternalStatement.CreateTable table = (ExternalStatement.CreateTable) parser.parse(
                "CREATE EXTERNAL TABLE analytics.events (id BIGINT) STORED AS PARQUET LOCATION 's3://bucket/events/' "
                        + "TABLE PROPERTIES ('comment'='a (b) it''s', 'numRows'='5')").orElseThrow();
        assertThat(table.properties().get("comment"), equalTo("a (b) it's"));
        assertThat(table.properties().get("numRows"), equalTo("5"));
    }

    @Test
    void parsesPartitionValuesContainingClosingParentheses() {
        ExternalStatement.AddPartitions add = (ExternalStatement.AddPartitions) parser.parse(
                "ALTER TABLE analytics.events ADD PARTITION (region='eu (west)') LOCATION 's3://bucket/events/eu/'").orElseThrow();
        assertThat(add.partitions().get(0).values().get("region"), equalTo("eu (west)"));
        assertThat(add.partitions().get(0).location(), equalTo("s3://bucket/events/eu/"));
    }

    @Test
    void parsesPartitionValuesWrittenWithoutQuotesAsTheGuideDoes() {
        ExternalStatement.AddPartitions add = (ExternalStatement.AddPartitions) parser.parse(
                "ALTER TABLE example_db.example_tbl0\nADD PARTITION (part=0, day = 2008-01) "
                        + "LOCATION 's3://test/s3/location/part=0/';").orElseThrow();
        assertThat(add.partitions().get(0).values(), equalTo(Map.of("part", "0", "day", "2008-01")));
    }

    @Test
    void parsesStatementsThatStartWithComments() {
        assertThat(parser.parse("-- drop it\n/* now */ DROP TABLE analytics.events").orElseThrow(),
                equalTo(new ExternalStatement.DropTable("analytics", "events", false, false)));
    }

    @Test
    void parsesQuotedNamesContainingDotsAndSpaces() {
        assertThat(parser.parse("DROP TABLE \"my.schema\".\"my table\"").orElseThrow(),
                equalTo(new ExternalStatement.DropTable("my.schema", "my table", false, false)));
        assertThat(parser.parse("DROP SCHEMA \"a b\" CASCADE").orElseThrow(),
                equalTo(new ExternalStatement.DropSchema("a b", false, true)));
    }

    @Test
    void rejectsIamRoleThatIsNotOneQuotedLiteral() {
        SpectrumSqlException exception = assertThrows(SpectrumSqlException.class, () -> parser.parse(
                "CREATE EXTERNAL SCHEMA a FROM DATA CATALOG DATABASE 'lake' IAM_ROLE 'arn'; DROP TABLE x"));
        assertThat(exception.sqlState(), equalTo("42601"));
    }

    @Test
    void reportsMissingStoredAsClearly() {
        SpectrumSqlException exception = assertThrows(SpectrumSqlException.class, () -> parser.parse(
                "CREATE EXTERNAL TABLE analytics.events (id BIGINT) LOCATION 's3://bucket/events/'"));
        assertThat(exception.getMessage(), equalTo("external table requires a STORED AS clause"));
    }

    @Test
    void keepsPropertyOrderAsWritten() {
        ExternalStatement.CreateTable table = (ExternalStatement.CreateTable) parser.parse(
                "CREATE EXTERNAL TABLE analytics.events (id BIGINT) STORED AS PARQUET LOCATION 's3://bucket/events/' "
                        + "TABLE PROPERTIES ('z'='1', 'a'='2', 'm'='3')").orElseThrow();
        assertThat(List.copyOf(table.properties().keySet()), equalTo(List.of("z", "a", "m")));
    }

    @Test
    void parsesCreateDatabaseFromIntegration() {
        ExternalStatement.CreateIntegrationDatabase database = (ExternalStatement.CreateIntegrationDatabase) parser.parse(
                "CREATE DATABASE Orders_DW FROM INTEGRATION 'a1b2c3d4-5678-90ab-cdef-EXAMPLE11111' DATABASE 'Orders';")
                .orElseThrow();
        assertThat(database.databaseName(), equalTo("orders_dw"));
        assertThat(database.integrationId(), equalTo("a1b2c3d4-5678-90ab-cdef-EXAMPLE11111"));
        assertThat(database.sourceDatabase(), equalTo("Orders"));
    }

    @Test
    void parsesCreateDatabaseFromIntegrationWithBareSourceDatabaseAndOptions() {
        ExternalStatement.CreateIntegrationDatabase database = (ExternalStatement.CreateIntegrationDatabase) parser.parse(
                "create database \"Sales\" from integration 'abc' database SourceDb SET HISTORY_MODE = true")
                .orElseThrow();
        assertThat(database.databaseName(), equalTo("Sales"));
        assertThat(database.sourceDatabase(), equalTo("sourcedb"));
    }

    @Test
    void parsesCreateDatabaseFromIntegrationWithoutSourceDatabase() {
        ExternalStatement.CreateIntegrationDatabase database = (ExternalStatement.CreateIntegrationDatabase) parser.parse(
                "CREATE DATABASE dw FROM INTEGRATION 'abc' SET REFRESH_INTERVAL 7200").orElseThrow();
        assertThat(database.sourceDatabase(), nullValue());
    }

    @Test
    void rejectsTrailingStatementsAfterIntegrationDatabaseOptions() {
        SpectrumSqlException error = assertThrows(SpectrumSqlException.class, () -> parser.parse(
                "CREATE DATABASE dw FROM INTEGRATION 'abc' DATABASE 'orders' SET x = 1; SELECT 1"));
        assertThat(error.sqlState(), equalTo("42601"));
    }

    @Test
    void leavesPlainCreateDatabaseToTheBackend() {
        assertThat(parser.parse("CREATE DATABASE dw").isPresent(), equalTo(false));
        assertThat(parser.parse("CREATE DATABASE dw WITH OWNER admin").isPresent(), equalTo(false));
    }

    @Test
    void parsesACatalogRoleBetweenTheDataRoleAndTheDatabaseClause() {
        String dataRoles = "arn:aws:iam::000000000000:role/R,arn:aws:iam::111122223333:role/Data";
        String catalogRoles = "arn:aws:iam::000000000000:role/C,arn:aws:iam::444455556666:role/Catalog";
        ExternalStatement.CreateSchema schema = (ExternalStatement.CreateSchema) parser.parse(
                "CREATE EXTERNAL SCHEMA lake FROM DATA CATALOG DATABASE 'sales' REGION 'us-east-1'\n"
                        + "IAM_ROLE '" + dataRoles + "'\ncatalog_role '" + catalogRoles + "'\n"
                        + "CREATE EXTERNAL DATABASE IF NOT EXISTS;").orElseThrow();
        assertThat(schema.iamRoleArn(), equalTo(dataRoles));
        assertThat(schema.catalogRoleArn(), equalTo(catalogRoles));
        assertThat(schema.createDatabaseIfNotExists(), equalTo(true));
    }

    @Test
    void aSchemaWithoutACatalogRoleHasNone() {
        ExternalStatement.CreateSchema schema = (ExternalStatement.CreateSchema) parser.parse(
                "CREATE EXTERNAL SCHEMA lake FROM DATA CATALOG DATABASE 'sales' "
                        + "IAM_ROLE 'arn:aws:iam::000000000000:role/R'").orElseThrow();
        assertThat(schema.catalogRoleArn(), nullValue());
    }

    @Test
    void rejectsTheCatalogOptionsOfAFederatedSession() {
        String create = "CREATE EXTERNAL SCHEMA lake FROM DATA CATALOG DATABASE 'sales' IAM_ROLE ";
        String role = "'arn:aws:iam::000000000000:role/R'";
        for (String options : List.of("'SESSION'", role + " CATALOG_ROLE 'session'", role + " CATALOG_ROLE default",
                role + " CATALOG_ROLE " + role + " CATALOG_ID '111122223333'")) {
            SpectrumSqlException error = assertThrows(SpectrumSqlException.class,
                    () -> parser.parse(create + options));
            assertThat(options, error.sqlState(), equalTo("0A000"));
        }
    }

    @Test
    void rejectsACatalogRoleThatIsNotAQuotedArn() {
        for (String role : List.of("''", "' '", "catalog")) {
            SpectrumSqlException error = assertThrows(SpectrumSqlException.class, () -> parser.parse(
                    "CREATE EXTERNAL SCHEMA lake FROM DATA CATALOG DATABASE 'sales' "
                            + "IAM_ROLE 'arn:aws:iam::000000000000:role/R' CATALOG_ROLE " + role));
            assertThat(role, error.sqlState(), equalTo("42601"));
            assertThat(error.getMessage(), equalTo("CATALOG_ROLE must be a single quoted role ARN"));
        }
    }
}
