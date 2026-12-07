package com.floci.test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3tables.S3TablesClient;
import software.amazon.awssdk.services.s3tables.model.BadRequestException;
import software.amazon.awssdk.services.s3tables.model.CreateNamespaceRequest;
import software.amazon.awssdk.services.s3tables.model.CreateTableBucketRequest;
import software.amazon.awssdk.services.s3tables.model.CreateTableRequest;
import software.amazon.awssdk.services.s3tables.model.CreateTableResponse;
import software.amazon.awssdk.services.s3tables.model.DeleteNamespaceRequest;
import software.amazon.awssdk.services.s3tables.model.DeleteTableBucketRequest;
import software.amazon.awssdk.services.s3tables.model.DeleteTableRequest;
import software.amazon.awssdk.services.s3tables.model.GetTableMetadataLocationRequest;
import software.amazon.awssdk.services.s3tables.model.GetTableMetadataLocationResponse;
import software.amazon.awssdk.services.s3tables.model.IcebergMetadata;
import software.amazon.awssdk.services.s3tables.model.IcebergSchema;
import software.amazon.awssdk.services.s3tables.model.OpenTableFormat;
import software.amazon.awssdk.services.s3tables.model.SchemaField;
import software.amazon.awssdk.services.s3tables.model.TableMetadata;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A table CreateTable describes with an Iceberg schema starts with a metadata file in its warehouse, which an Iceberg
 * client reads through S3; one created without a schema has no metadata location yet.
 */
class S3TablesIcebergMetadataTest {
    private static final String NAMESPACE = "analytics";

    private static S3TablesClient client;
    private static S3Client s3;
    private static String bucketArn;
    private static final List<String> TABLES = new ArrayList<>();

    @BeforeAll
    static void setup() {
        client = TestFixtures.s3tablesClient();
        s3 = TestFixtures.s3Client();
        bucketArn = client.createTableBucket(CreateTableBucketRequest.builder()
                .name(TestFixtures.uniqueName("iceberg-metadata")).build()).arn();
        client.createNamespace(CreateNamespaceRequest.builder().tableBucketARN(bucketArn).namespace(NAMESPACE).build());
    }

    @AfterAll
    static void cleanup() {
        if (client == null) {
            return;
        }
        if (bucketArn != null) {
            for (String table : TABLES) {
                cleanup("table " + table, () -> client.deleteTable(DeleteTableRequest.builder()
                        .tableBucketARN(bucketArn).namespace(NAMESPACE).name(table).build()));
            }
            cleanup("namespace " + NAMESPACE, () -> client.deleteNamespace(DeleteNamespaceRequest.builder()
                    .tableBucketARN(bucketArn).namespace(NAMESPACE).build()));
            cleanup("table bucket " + bucketArn, () -> client.deleteTableBucket(DeleteTableBucketRequest.builder()
                    .tableBucketARN(bucketArn).build()));
        }
        client.close();
        s3.close();
    }

    private static void cleanup(String resource, Runnable deletion) {
        try {
            deletion.run();
        } catch (Exception exception) {
            System.err.printf("S3 Tables Iceberg metadata test cleanup failed for %s: %s%n", resource,
                    exception.getMessage());
        }
    }

    private static CreateTableResponse create(String name, TableMetadata metadata) {
        CreateTableResponse created = client.createTable(CreateTableRequest.builder().tableBucketARN(bucketArn)
                .namespace(NAMESPACE).name(name).format(OpenTableFormat.ICEBERG).metadata(metadata).build());
        TABLES.add(name);
        return created;
    }

    private static GetTableMetadataLocationResponse metadataLocation(String name) {
        return client.getTableMetadataLocation(GetTableMetadataLocationRequest.builder()
                .tableBucketARN(bucketArn).namespace(NAMESPACE).name(name).build());
    }

    private static JsonNode written(GetTableMetadataLocationResponse location) throws Exception {
        String warehouse = location.warehouseLocation().replaceAll("/$", "");
        String bucket = warehouse.substring("s3://".length());
        String key = location.metadataLocation().substring(warehouse.length() + 1);
        return new ObjectMapper().readTree(s3.getObjectAsBytes(GetObjectRequest.builder()
                .bucket(bucket).key(key).build()).asByteArray());
    }

    @Test
    void aSchemaGivesTheTableItsFirstMetadataFile() throws Exception {
        String name = TestFixtures.uniqueName("described").replace('-', '_');
        CreateTableResponse created = create(name, TableMetadata.builder().iceberg(IcebergMetadata.builder()
                .schema(IcebergSchema.builder().fields(
                        SchemaField.builder().name("id").type("long").required(true).build(),
                        SchemaField.builder().name("name").type("string").build()).build()).build()).build());

        GetTableMetadataLocationResponse location = metadataLocation(name);
        String warehouse = location.warehouseLocation().replaceAll("/$", "");
        assertThat(location.versionToken()).isEqualTo(created.versionToken());
        assertThat(location.metadataLocation()).startsWith(warehouse + "/metadata/00000-").endsWith(".metadata.json");

        JsonNode metadata = written(location);
        assertThat(metadata.path("format-version").asInt()).isEqualTo(2);
        assertThat(metadata.path("location").asText()).isEqualTo(warehouse);
        JsonNode fields = metadata.path("schemas").get(0).path("fields");
        assertThat(fields.get(0).path("id").asInt()).isEqualTo(1);
        assertThat(fields.get(0).path("name").asText()).isEqualTo("id");
        assertThat(fields.get(0).path("required").asBoolean()).isTrue();
        assertThat(fields.get(1).path("id").asInt()).isEqualTo(2);
        assertThat(fields.get(1).path("required").asBoolean()).isFalse();
        assertThat(metadata.path("properties").path("write.parquet.compression-codec").asText()).isEqualTo("zstd");
    }

    @Test
    void formatVersionThreeAndPropertiesShapeTheFirstMetadataFile() throws Exception {
        String name = TestFixtures.uniqueName("v3").replace('-', '_');
        create(name, TableMetadata.builder().iceberg(IcebergMetadata.builder()
                .schema(IcebergSchema.builder().fields(
                        SchemaField.builder().name("at").type("timestamp_ns").build()).build())
                .properties(Map.of("format-version", "3", "custom.key", "v")).build()).build());

        JsonNode metadata = written(metadataLocation(name));
        assertThat(metadata.path("format-version").asInt()).isEqualTo(3);
        assertThat(metadata.path("next-row-id").asLong()).isZero();
        assertThat(metadata.path("schemas").get(0).path("fields").get(0).path("type").asText())
                .isEqualTo("timestamp_ns");
        assertThat(metadata.path("properties").path("custom.key").asText()).isEqualTo("v");
        assertThat(metadata.path("properties").path("write.parquet.compression-codec").asText()).isEqualTo("zstd");
        assertThat(metadata.path("properties").has("format-version")).isFalse();
    }

    @Test
    void aVersionThreeTypeOnAVersionTwoTableIsRefused() {
        String name = TestFixtures.uniqueName("refused").replace('-', '_');
        assertThatThrownBy(() -> create(name, TableMetadata.builder().iceberg(IcebergMetadata.builder()
                .schema(IcebergSchema.builder().fields(
                        SchemaField.builder().name("at").type("timestamp_ns").build()).build()).build()).build()))
                .isInstanceOf(BadRequestException.class)
                .hasMessageContaining("The specified metadata is not valid");
    }

    @Test
    void noSchemaLeavesNoMetadataLocation() {
        String name = TestFixtures.uniqueName("bare").replace('-', '_');
        create(name, null);

        GetTableMetadataLocationResponse location = metadataLocation(name);
        assertThat(location.metadataLocation()).isNull();
        assertThat(location.warehouseLocation()).startsWith("s3://");
    }
}
