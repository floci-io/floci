package io.floci.aws.services.glue.iceberg;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.s3.S3Service;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/** The first metadata file of a table S3 Tables' CreateTable describes with a schema, as AWS writes it. */
class S3TablesIcebergMetadataWriterTest {

    private static final String WAREHOUSE = "s3://0f8e--table-s3";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final S3Service s3 = mock(S3Service.class);
    private final S3TablesIcebergMetadataWriter writer = new S3TablesIcebergMetadataWriter(s3, mapper,
            Clock.fixed(Instant.ofEpochMilli(1_796_646_473_123L), ZoneOffset.UTC));

    private JsonNode written(String metadataLocation) throws Exception {
        ArgumentCaptor<String> key = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<byte[]> body = ArgumentCaptor.forClass(byte[].class);
        verify(s3).putObject(eq("0f8e--table-s3"), key.capture(), body.capture(), eq("application/json"), isNull());
        assertEquals(WAREHOUSE + "/" + key.getValue(), metadataLocation);
        return mapper.readTree(body.getValue());
    }

    @Test
    void theFirstFileIsVersionZeroInTheWarehousesMetadataFolder() throws Exception {
        String location = writer.writeInitialMetadata(WAREHOUSE + "/", Map.of("schema", Map.of("fields",
                List.of(Map.of("name", "id", "type", "long")))));

        assertTrue(location.matches("s3://0f8e--table-s3/metadata/00000-[0-9a-f-]{36}\\.metadata\\.json"), location);
        JsonNode metadata = written(location);
        assertEquals(WAREHOUSE, JsonNodes.asText(metadata.path("location")));
        assertEquals(1_796_646_473_123L, metadata.path("last-updated-ms").asLong());
    }

    @Test
    void fieldsTakeTheirPositionAsIdAndAreOptionalUnlessRequired() throws Exception {
        String location = writer.writeInitialMetadata(WAREHOUSE, Map.of("schema", Map.of("fields", List.of(
                Map.of("name", "id", "type", "long", "required", true),
                Map.of("name", "name", "type", "string")))));

        JsonNode metadata = written(location);
        assertEquals(mapper.readTree("""
                [{"type":"struct","schema-id":0,"fields":[{"id":1,"name":"id","required":true,"type":"long"},
                {"id":2,"name":"name","required":false,"type":"string"}]}]"""), metadata.path("schemas"));
        assertEquals(2, metadata.path("format-version").asInt());
        assertTrue(metadata.path("next-row-id").isMissingNode());
        assertEquals(0, metadata.path("current-schema-id").asInt());
        assertEquals(2, metadata.path("last-column-id").asInt());
        assertEquals(mapper.readTree("[{\"spec-id\":0,\"fields\":[]}]"), metadata.path("partition-specs"));
        assertEquals(999, metadata.path("last-partition-id").asInt());
        assertEquals(mapper.readTree("[{\"order-id\":0,\"fields\":[]}]"), metadata.path("sort-orders"));
        assertEquals(mapper.readTree("{\"write.parquet.compression-codec\":\"zstd\"}"), metadata.path("properties"));
        assertEquals(-1L, JsonNodes.asLong(metadata.path("current-snapshot-id"), -1L));
        assertEquals(0, metadata.path("snapshots").size());
    }

    @Test
    void aSchemaWithNoFieldsIsAnEmptyTable() throws Exception {
        String location = writer.writeInitialMetadata(WAREHOUSE, Map.of("schema", Map.of("fields", List.of())));

        JsonNode metadata = written(location);
        assertEquals(0, metadata.path("schemas").get(0).path("fields").size());
        assertEquals(0, metadata.path("last-column-id").asInt());
    }

    @Test
    void fieldIdsGivenForEveryFieldAreRenumberedInOrder() throws Exception {
        String location = writer.writeInitialMetadata(WAREHOUSE, Map.of("schema", Map.of("fields", List.of(
                Map.of("id", 10, "name", "id", "type", "long"), Map.of("id", 20, "name", "name", "type", "string")))));

        JsonNode fields = written(location).path("schemas").get(0).path("fields");
        assertEquals(1, fields.get(0).path("id").asInt());
        assertEquals(2, fields.get(1).path("id").asInt());
    }

    @Test
    void primitiveTypesAreAcceptedInAnyCaseAndWrittenAsIcebergWritesThem() throws Exception {
        String location = writer.writeInitialMetadata(WAREHOUSE, Map.of("schema", Map.of("fields", List.of(
                Map.of("name", "price", "type", "Decimal(10,2)"), Map.of("name", "hash", "type", "fixed[ 16 ]"),
                Map.of("name", "at", "type", "timestamptz"), Map.of("name", "max", "type", "decimal(38, 0)"),
                Map.of("name", "whole", "type", "decimal(4, 4)")))));

        JsonNode fields = written(location).path("schemas").get(0).path("fields");
        assertEquals("decimal(10, 2)", fields.get(0).path("type").asText());
        assertEquals("fixed[16]", fields.get(1).path("type").asText());
        assertEquals("timestamptz", fields.get(2).path("type").asText());
        assertEquals("decimal(38, 0)", fields.get(3).path("type").asText());
        assertEquals("decimal(4, 4)", fields.get(4).path("type").asText());
    }

    @Test
    void formatVersionThreeWritesAVersionThreeTableWithItsTypes() throws Exception {
        String location = writer.writeInitialMetadata(WAREHOUSE, Map.of(
                "schema", Map.of("fields", List.of(Map.of("name", "at", "type", "timestamp_ns"),
                        Map.of("name", "atz", "type", "TIMESTAMPTZ_NS"), Map.of("name", "doc", "type", "variant"),
                        Map.of("name", "u", "type", "unknown", "required", false), Map.of("name", "g", "type", "geometry"))),
                "properties", Map.of("format-version", "3")));

        JsonNode metadata = written(location);
        assertEquals(3, metadata.path("format-version").asInt());
        assertEquals(0L, metadata.path("next-row-id").asLong());
        assertEquals("timestamptz_ns", metadata.path("schemas").get(0).path("fields").get(1).path("type").asText());
        assertEquals(mapper.readTree("{\"write.parquet.compression-codec\":\"zstd\"}"), metadata.path("properties"));
    }

    @Test
    void formatVersionTwoGivenIsTheDefault() throws Exception {
        String location = writer.writeInitialMetadata(WAREHOUSE, Map.of(
                "schema", Map.of("fields", List.of(Map.of("name", "id", "type", "long"))),
                "properties", Map.of("format-version", "2")));

        JsonNode metadata = written(location);
        assertEquals(2, metadata.path("format-version").asInt());
        assertTrue(metadata.path("properties").path("format-version").isMissingNode());
    }

    @Test
    void formatVersionOneIsAcceptedWithoutAFile() {
        String location = writer.writeInitialMetadata(WAREHOUSE, Map.of(
                "schema", Map.of("fields", List.of(Map.of("name", "id", "type", "long"))),
                "properties", Map.of("format-version", "1")));

        assertNull(location);
        verifyNoInteractions(s3);
    }

    @Test
    void propertiesAreKeptAndAGivenCodecReplacesTheDefault() throws Exception {
        String location = writer.writeInitialMetadata(WAREHOUSE, Map.of(
                "schema", Map.of("fields", List.of(Map.of("name", "id", "type", "long"))),
                "properties", Map.of("custom.key", "v", "write.parquet.compression-codec", "snappy")));

        assertEquals(mapper.readTree("{\"custom.key\":\"v\",\"write.parquet.compression-codec\":\"snappy\"}"),
                written(location).path("properties"));
    }

    @Test
    void customPropertiesSitBesideTheDefaultCodec() throws Exception {
        String location = writer.writeInitialMetadata(WAREHOUSE, Map.of(
                "schema", Map.of("fields", List.of(Map.of("name", "id", "type", "long"))),
                "properties", Map.of("custom.key", "v")));

        assertEquals(mapper.readTree("{\"custom.key\":\"v\",\"write.parquet.compression-codec\":\"zstd\"}"),
                written(location).path("properties"));
    }

    @Test
    void metadataThatDescribesNoIcebergTableIsRefusedBeforeAnythingIsWritten() {
        Map<String, String> id = Map.of("name", "id", "type", "long");
        List<Map<String, ?>> refused = List.of(
                Map.of("properties", Map.of("format-version", "3")),
                Map.of("schema", Map.of()),
                withFields(List.of(Map.of("name", "id"))),
                withFields(List.of(Map.of("type", "long"))),
                withFields(List.of(Map.of("name", " ", "type", "long"))),
                withFields(List.of(Map.of("name", "id", "type", 5))),
                withFields(List.of(id, id)),
                withFields(List.of(Map.of("name", "id", "type", "varchar"))),
                withFields(List.of(Map.of("name", "tags", "type", "list<string>"))),
                withFields(List.of(Map.of("name", "id", "type", "long", "required", "true"))),
                withFields(List.of("id")),
                withFields(List.of(Map.of("name", "d", "type", "decimal(39,2)"))),
                withFields(List.of(Map.of("name", "d", "type", "decimal(0,0)"))),
                withFields(List.of(Map.of("name", "d", "type", "decimal(2,3)"))),
                withFields(List.of(Map.of("name", "hash", "type", "fixed[0]"))),
                Map.of("schema", Map.of("fields", List.of(Map.of("name", "u", "type", "unknown", "required", true))),
                        "properties", Map.of("format-version", "3")),
                withFields(List.of(Map.of("name", "t", "type", "timestamp_ns"))),
                withFields(List.of(Map.of("name", "t", "type", "timestamptz_ns"))),
                withFields(List.of(Map.of("name", "v", "type", "variant"))),
                withFields(List.of(Map.of("id", 5, "name", "a", "type", "long"), Map.of("name", "b", "type", "long"))),
                withFields(List.of(Map.of("id", 1, "name", "a", "type", "long"),
                        Map.of("id", 1, "name", "b", "type", "long"))),
                withFields(List.of(Map.of("id", "1", "name", "a", "type", "long"))),
                Map.of("schema", Map.of("fields", List.of(Map.of("name", "t", "type", "timestamp_ns"))),
                        "properties", Map.of("format-version", "1")),
                Map.of("properties", Map.of("format-version", "1")),
                Map.of("schema", Map.of("fields", List.of(id)), "properties", Map.of("format-version", "4")),
                Map.of("schema", Map.of("fields", List.of(id)), "properties", Map.of("format-version", "abc")),
                Map.of("schema", Map.of("fields", List.of(id)), "properties", Map.of("format-version", 3)),
                Map.of("schema", Map.of("fields", List.of(id)), "properties", List.of()));
        for (Map<String, ?> iceberg : refused) {
            AwsException error = assertThrows(AwsException.class, () -> writer.writeInitialMetadata(WAREHOUSE, iceberg));

            assertEquals("BadRequestException", error.getErrorCode(), iceberg.toString());
            assertEquals("The specified metadata is not valid", error.getMessage(), iceberg.toString());
            assertEquals(400, error.getHttpStatus(), iceberg.toString());
        }
        verifyNoInteractions(s3);
    }

    private static Map<String, ?> withFields(List<?> fields) {
        return Map.of("schema", Map.of("fields", fields));
    }
}
