package io.floci.aws.services.s3tables;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3tables.model.S3Table;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Which CreateTable requests write a table's first Iceberg metadata file, and what a failed write leaves behind. */
class S3TablesCreateTableMetadataTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "111111111111";
    private static final Map<String, Object> SCHEMA = Map.of("fields", List.of(
            Map.of("name", "id", "type", "long", "required", true), Map.of("name", "name", "type", "string")));

    private S3Service s3;
    private IcebergTableMetadataWriter writer;
    private S3TablesService service;
    private String bucket;

    @BeforeEach
    void setUp() {
        s3 = mock(S3Service.class);
        when(s3.listObjectVersions(anyString(), any(), any(), anyInt(), any(), any()))
                .thenReturn(new S3Service.ListVersionsResult(List.of(), List.of(), false, null, null));
        when(s3.listObjectsWithPrefixes(anyString(), any(), any(), anyInt(), any(), any()))
                .thenReturn(new S3Service.ListObjectsResult(List.of(), List.of(), false, null));
        writer = mock(IcebergTableMetadataWriter.class);
        service = new S3TablesService(new InMemoryStorageFactory(ACCOUNT), new RegionResolver(REGION, ACCOUNT), s3,
                writer);
        bucket = service.createTableBucket("lake", null, null, Map.of(), REGION).getArn();
        service.createNamespace(bucket, List.of("sales"), REGION);
    }

    private S3Table create(Object metadata) {
        return service.createTable(bucket, "sales", "orders", "ICEBERG", metadata, null, null, Map.of(), REGION);
    }

    @Test
    void aSchemaWritesTheFirstMetadataFileInTheTablesWarehouse() {
        Map<String, Object> iceberg = Map.of("schema", SCHEMA);
        when(writer.writeInitialMetadata(anyString(), any())).thenAnswer(call -> call.getArgument(0)
                + "/metadata/00000-a.metadata.json");

        S3Table table = create(Map.of("iceberg", iceberg));

        verify(writer).writeInitialMetadata(table.getWarehouseLocation(), iceberg);
        assertEquals(table.getWarehouseLocation() + "/metadata/00000-a.metadata.json", table.getMetadataLocation());
        assertEquals(table.getMetadataLocation(),
                service.getTable(bucket, "sales", "orders", REGION).getMetadataLocation());
    }

    @Test
    void noSchemaAndNoPropertiesOrASchemaV2WriteNoMetadata() {
        for (Object metadata : new Object[] {null, Map.of("iceberg", Map.of()), Map.of("iceberg", Map.of(
                "schemaV2", Map.of("type", "struct", "fields", List.of()), "properties", Map.of("k", "v")))}) {
            S3Table table = create(metadata);

            assertNull(table.getMetadataLocation(), String.valueOf(metadata));
            service.deleteTable(bucket, "sales", "orders", REGION);
        }
        verify(writer, never()).writeInitialMetadata(anyString(), any());
    }

    @Test
    void aTableTheWriterWritesNoFileForHasNoMetadataLocation() {
        Map<String, Object> iceberg = Map.of("schema", SCHEMA, "properties", Map.of("format-version", "1"));

        S3Table table = create(Map.of("iceberg", iceberg));

        verify(writer).writeInitialMetadata(table.getWarehouseLocation(), iceberg);
        assertNull(table.getMetadataLocation());
        assertEquals(List.of("orders"), service.listTables(bucket, "sales", null, REGION).stream()
                .map(S3Table::getName).toList());
    }

    @Test
    void propertiesWithoutASchemaGoToTheWriterToBeRefused() {
        Map<String, Object> iceberg = Map.of("properties", Map.of("format-version", "3"));
        when(writer.writeInitialMetadata(anyString(), any()))
                .thenThrow(new AwsException("BadRequestException", "The specified metadata is not valid", 400));

        assertThrows(AwsException.class, () -> create(Map.of("iceberg", iceberg)));

        verify(writer).writeInitialMetadata(anyString(), eq(iceberg));
        assertTrue(service.listTables(bucket, "sales", null, REGION).isEmpty());
    }

    @Test
    void aFailedWriteLeavesNoTableAndNoWarehouse() {
        when(writer.writeInitialMetadata(anyString(), any())).thenThrow(new IllegalStateException("disk full"));

        assertThrows(IllegalStateException.class, () -> create(Map.of("iceberg", Map.of("schema", SCHEMA))));

        assertTrue(service.listTables(bucket, "sales", null, REGION).isEmpty());
        verify(s3).deleteBucket(anyString());
    }
}
