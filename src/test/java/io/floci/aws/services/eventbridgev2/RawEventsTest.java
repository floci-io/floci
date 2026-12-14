package io.floci.aws.services.eventbridgev2;

import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.node.StringNode;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RawEventsTest {
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String NOT_JSON = "Data is not valid JSON but contentType is application/json";
    private static final String TOO_DEEP = "Data exceeds the maximum supported JSON nesting depth of 999";
    private static final String GLUE = "arn:aws:glue:us-east-1:000000000000:registry/r";

    // ──────────────────────────── Content types ────────────────────────────

    @ParameterizedTest
    @ValueSource(strings = {"application/json; charset=utf-8", "APPLICATION/JSON", "application/json ", "text/plain",
            "application/xml", "application/Avro"})
    void aContentTypeOutsideTheFourIsRefusedWithTheExactList(String contentType) {
        assertEquals("Unsupported contentType: " + contentType + ". Supported types: application/json, "
                + "application/avro, application/protobuf, application/octet-stream.",
                read(request(null), entry("{}".getBytes(StandardCharsets.UTF_8), contentType, null)).refusal());
    }

    @ParameterizedTest
    @ValueSource(strings = {"application/avro", "application/protobuf"})
    void anOpenFormatEntryReachesTheOpenFormatWithTheRegistryAndItsBytes(String contentType) {
        List<Object> seen = new ArrayList<>();
        RawEvents.OpenFormat openFormat = (registry, type, data) -> {
            seen.add(registry);
            seen.add(type);
            seen.add(data);
            return RawEvents.Entry.refused("from the open format");
        };
        byte[] data = {1, 2};

        RawEvents.Entry read = RawEvents.read(request("{\"RegistryUri\":\"" + GLUE + "\"}"),
                entry(data, contentType, null), openFormat);

        assertEquals("from the open format", read.refusal());
        assertEquals(json("{\"RegistryUri\":\"" + GLUE + "\"}"), seen.get(0));
        assertEquals(contentType, seen.get(1));
        assertArrayEquals(data, (byte[]) seen.get(2));
        RawEvents.read(request(null), entry(data, contentType, null), openFormat);
        assertTrue(((JsonNode) seen.get(3)).isMissingNode());
    }

    @Test
    void theRegistryIsIgnoredForJsonAndBytes() {
        ObjectNode request = request("{\"RegistryUri\":\"https://registry.example.com\"}");
        RawEvents.OpenFormat neverCalled = (registry, type, data) -> {
            throw new AssertionError("not an open format");
        };

        assertNull(RawEvents.read(request, entry("{}".getBytes(StandardCharsets.UTF_8), "application/json", null),
                neverCalled).refusal());
        assertNull(RawEvents.read(request, entry(new byte[] {1}, "application/octet-stream", null), neverCalled)
                .refusal());
    }

    // ──────────────────────────── JSON ────────────────────────────

    @ParameterizedTest
    @ValueSource(strings = {"{\"a\":1}", "[1,2]", "\"s\"", "12.50", "null", "true", "  {\"n\":1.50}\n", "0", "-0.0",
            "\"\\ud800\"", "{\"a\":{\"x\":1},\"b\":{\"x\":2}}"})
    void anyJsonValueIsAcceptedAndItsTextIsKeptAsSent(String text) {
        RawEvents.Entry read = read(request(null), jsonEntry(text));

        assertNull(read.refusal(), text);
        assertEquals(text, read.rawData());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   ", "{\"x\":1,\"x\":2}", "{\"a\":{\"x\":1,\"x\":2}}", "[{\"x\":1,\"x\":2}]",
            "{\"a\":1}{\"b\":2}", "1 2", "{\"a\":1} trailing", "{\"nan\":NaN}", "{'a':1}", "{\"a\":1,/*x*/\"b\":2}",
            "{\"a\":1,}", "01", "{\"a\":", "{bad"})
    void textThatIsNotOneStrictJsonValueIsRefusedAsNotJson(String text) {
        assertEquals(NOT_JSON, read(request(null), jsonEntry(text)).refusal(), text);
    }

    @Test
    void bytesThatAreNotUtf8AreNotJson() {
        byte[] overlong = {'"', (byte) 0xC0, (byte) 0x80, '"'};

        assertEquals(NOT_JSON, read(request(null), entry(overlong, "application/json", null)).refusal());
        assertEquals(NOT_JSON, read(request(null), entry("{\"a\":1}".getBytes(StandardCharsets.UTF_16LE),
                "application/json", null)).refusal());
    }

    @Test
    void aByteOrderMarkIsRefusedBeforeAnythingElse() {
        byte[] json = "{\"a\":1}".getBytes(StandardCharsets.UTF_8);
        byte[] withBom = new byte[json.length + 3];
        withBom[0] = (byte) 0xEF;
        withBom[1] = (byte) 0xBB;
        withBom[2] = (byte) 0xBF;
        System.arraycopy(json, 0, withBom, 3, json.length);

        assertEquals("Payload must not begin with a UTF-8 BOM (byte order mark)",
                read(request(null), entry(withBom, "application/json", null)).refusal());
        assertEquals("Payload must not begin with a UTF-8 BOM (byte order mark)",
                read(request(null), entry(new byte[] {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF}, "application/json",
                        null)).refusal());
        assertNull(read(request(null), entry(withBom, "application/octet-stream", null)).refusal());
    }

    @Test
    void aValueNested999DeepIsAcceptedAndOneNested1000DeepIsTooDeep() {
        assertNull(read(request(null), jsonEntry(nested(999))).refusal());
        assertEquals(TOO_DEEP, read(request(null), jsonEntry(nested(1000))).refusal());
        assertNull(read(request(null), jsonEntry(nested(999) + " ")).refusal());
        assertEquals(TOO_DEEP, read(request(null), jsonEntry("{\"a\":".repeat(1000))).refusal());
    }

    @Test
    void aValueThatIsNeverClosedIsTooDeepOnceItGetsThere() {
        assertEquals(TOO_DEEP, read(request(null), jsonEntry("[".repeat(1000))).refusal());
        assertEquals(TOO_DEEP, read(request(null), jsonEntry("[".repeat(5000))).refusal());
        assertEquals(NOT_JSON, read(request(null), jsonEntry("[".repeat(999))).refusal());
    }

    @Test
    void textBrokenBeforeItGetsDeepIsNotJsonAndSoIsASecondValueHoweverDeep() {
        assertEquals(NOT_JSON, read(request(null), jsonEntry("[".repeat(500) + "x" + "[".repeat(2000))).refusal());
        assertEquals(NOT_JSON, read(request(null), jsonEntry("{\"a\":1,\"a\":2,\"b\":" + "[".repeat(1200)))
                .refusal());
        assertEquals(NOT_JSON, read(request(null), jsonEntry("[1]" + "[".repeat(1200))).refusal());
        assertEquals(NOT_JSON, read(request(null), jsonEntry("1 " + nested(1200))).refusal());
    }

    @Test
    void aNumberOf1000DigitsIsAcceptedAndOneMoreIsNotJson() {
        assertNull(read(request(null), jsonEntry("1".repeat(1000))).refusal());
        assertEquals(NOT_JSON, read(request(null), jsonEntry("1".repeat(1001))).refusal());
    }

    // ──────────────────────────── Bytes ────────────────────────────

    @Test
    void anOctetStreamIsItsBase64TextAndEmptyBytesAreNull() {
        RawEvents.Entry read = read(request(null), entry(new byte[] {1, 2, 3}, "application/octet-stream", null));

        assertNull(read.refusal());
        assertEquals("AQID", read.data().asString());
        assertEquals("AQID", read.rawData());
        RawEvents.Entry empty = read(request(null), entry(new byte[0], "application/octet-stream", null));
        assertTrue(empty.data().isNull());
        assertEquals("", empty.rawData());
    }

    // ──────────────────────────── Hash and size ────────────────────────────

    @Test
    void theHashCoversTheDataBytesAndTheMetadataAndNothingElse() {
        byte[] data = "{\"a\":1}".getBytes(StandardCharsets.UTF_8);
        String hash = RawEvents.contentHash(entry(data, "application/json", "{\"k\":\"v\",\"j\":\"w\"}"));

        assertEquals(hash, RawEvents.contentHash(entry(data, "application/octet-stream", "{\"j\":\"w\",\"k\":\"v\"}")));
        assertEquals(hash, WebhookEvents.contentHash(data, Map.of("k", "v", "j", "w")));
        ObjectNode other = entry(data, "application/json", "{\"k\":\"v\",\"j\":\"w\"}");
        other.withObject("/SystemMetadata").put("EventGroupId", "g").put("DeduplicationId", "d");
        assertEquals(hash, RawEvents.contentHash(other));
        assertNotEquals(hash, RawEvents.contentHash(entry(data, "application/json", "{\"k\":\"v\"}")));
        assertNotEquals(hash, RawEvents.contentHash(entry("{\"a\": 1}".getBytes(StandardCharsets.UTF_8),
                "application/json", "{\"k\":\"v\",\"j\":\"w\"}")));
    }

    @Test
    void absentMetadataDiffersFromEmptyMetadata() {
        byte[] data = {1};

        assertNotEquals(RawEvents.contentHash(entry(data, "application/octet-stream", null)),
                RawEvents.contentHash(entry(data, "application/octet-stream", "{}")));
        assertEquals(WebhookEvents.contentHash(data, null),
                RawEvents.contentHash(entry(data, "application/octet-stream", null)));
        assertEquals(WebhookEvents.contentHash(data, Map.of()),
                RawEvents.contentHash(entry(data, "application/octet-stream", "{}")));
    }

    @Test
    void theSizeIsTheDataBytesAndTheUtf8BytesOfMetadataKeysAndValues() {
        assertEquals(3, RawEvents.size(entry(new byte[3], "application/json", null)));
        assertEquals(3 + 1 + 2 + 2 + 4, RawEvents.size(entry(new byte[3], "application/json",
                "{\"k\":\"é\",\"ab\":\"😀\"}")));
    }

    // ──────────────────────────── Event ────────────────────────────

    @Test
    void theMetadataComesInTheOrderOfADefaultHashMap() {
        ObjectNode entry = entry(new byte[] {1}, "application/octet-stream", "{\"tenant\":\"1\",\"zeta\":\"2\","
                + "\"alpha\":\"3\",\"Beta\":\"4\",\"x-1\":\"5\",\"aws-x\":\"6\",\"m.n\":\"7\",\"é\":\"8\"}");
        RawEvents.Entry read = read(request(null), entry);

        PublishedEvent event = RawEvents.event(read, entry, new EventIds("g", "d"),
                Instant.parse("2026-12-07T00:00:00Z"), "e", "1000");

        List<String> keys = new ArrayList<>();
        event.metadata().propertyNames().forEach(keys::add);
        assertEquals(List.of("zeta", "aws-x", "alpha", "é", "m.n", "x-1", "tenant", "Beta"), keys);
        assertEquals("g", event.systemMetadata().path("EventGroupId").asString());
        assertEquals("d", event.systemMetadata().path("DeduplicationId").asString());
        assertEquals("application/octet-stream", event.systemMetadata().path("ContentType").asString());
        assertEquals("AQ==", event.rawData());
    }

    @Test
    void aDecodedEntrysSystemMetadataHasTheSchemaKeysAfterTheIngestionTime() {
        ObjectNode entry = entry(new byte[] {1}, "application/avro", null);
        RawEvents.Entry read = new RawEvents.Entry(null, StringNode.valueOf("x"), "\"x\"", "id-1", "Glue", 3);

        PublishedEvent event = RawEvents.event(read, entry, new EventIds("g", "d"),
                Instant.parse("2026-12-07T00:00:00Z"), "e", "1000");

        List<String> keys = new ArrayList<>();
        event.systemMetadata().propertyNames().forEach(keys::add);
        assertEquals(List.of("EventGroupId", "DeduplicationId", "ContentType", "aws:IngestionTime", "aws:SchemaId",
                "aws:RegistryType", "aws:EventId", "aws:SequenceNumber", "aws:DeliveryType"), keys);
        assertEquals("id-1", event.systemMetadata().path("aws:SchemaId").asString());
        assertEquals("Glue", event.systemMetadata().path("aws:RegistryType").asString());
    }

    private static String nested(int depth) {
        return "[".repeat(depth) + "]".repeat(depth);
    }

    private static RawEvents.Entry read(ObjectNode request, JsonNode entry) {
        return RawEvents.read(request, entry, RawEntries.OPEN_FORMAT);
    }

    private static ObjectNode request(String registry) {
        ObjectNode request = MAPPER.createObjectNode();
        if (registry != null) {
            request.set("SchemaRegistryConfiguration", json(registry));
        }
        return request;
    }

    private static ObjectNode jsonEntry(String text) {
        return entry(text.getBytes(StandardCharsets.UTF_8), "application/json", null);
    }

    private static ObjectNode entry(byte[] data, String contentType, String metadata) {
        ObjectNode entry = RawEntries.of(data, contentType);
        if (metadata != null) {
            entry.set("Metadata", json(metadata));
        }
        return entry;
    }

    private static JsonNode json(String value) {
        try {
            return MAPPER.readTree(value);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }
}
