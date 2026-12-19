package io.floci.aws.services.eventbridgev2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.NullNode;
import tools.jackson.databind.node.StringNode;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * The events of a {@code PutRawEvents} request: what refuses an entry, how its data is read, the hash
 * {@code CONTENT_BASED} deduplication compares and the event it becomes.
 */
final class RawEvents {
    static final String JSON = "application/json";
    static final int MAX_TOTAL_BYTES = 1_048_576;

    static final String AVRO = "application/avro";
    static final String PROTOBUF = "application/protobuf";
    static final long NOT_COUNTED = -1;
    static final int MAX_JSON_DEPTH = 999;

    private RawEvents() {
    }

    /**
     * An entry read as far as it is accepted: {@code refusal} is the {@code ValidationError} message when it is
     * refused, and otherwise {@code data} is the element filters read and {@code rawData} the text a {@code RAW}
     * delivery passes on. {@code size} is what the total checked after reading counts for its data, or
     * {@link #NOT_COUNTED}.
     */
    record Entry(String refusal, JsonNode data, String rawData, String schemaId, String registryType, long size) {

        static Entry refused(String message) {
            return new Entry(message, null, null, null, null, NOT_COUNTED);
        }

        static Entry refusedCounted(String message, long size) {
            return new Entry(message, null, null, null, null, size);
        }
    }

    @FunctionalInterface
    interface OpenFormat {
        Entry read(JsonNode registry, String contentType, byte[] data);
    }

    static Entry read(JsonNode request, JsonNode entry, OpenFormat openFormat) {
        String contentType = JsonNodes.asText(entry.path("SystemMetadata").path("ContentType"));
        byte[] bytes = entry.get("Data").binaryValue();
        return switch (contentType) {
            case JSON -> readJson(bytes);
            case PublishedEvent.OCTET_STREAM -> readBytes(bytes);
            case AVRO, PROTOBUF -> openFormat.read(request.path("SchemaRegistryConfiguration"),
                    contentType, bytes);
            default -> Entry.refused("Unsupported contentType: " + contentType + ". Supported types: " + JSON + ", "
                    + AVRO + ", " + PROTOBUF + ", " + PublishedEvent.OCTET_STREAM + ".");
        };
    }

    /** A forwarded event's bytes: Floci's events are JSON, the envelope included, or bytes. */
    static Entry readForwarded(String contentType, byte[] bytes) {
        return PublishedEvent.OCTET_STREAM.equals(contentType) ? readBytes(bytes) : readJson(bytes);
    }

    private static Entry readBytes(byte[] bytes) {
        String text = Base64.getEncoder().encodeToString(bytes);
        return new Entry(null, bytes.length == 0 ? NullNode.getInstance() : StringNode.valueOf(text), text,
                null, null, bytes.length);
    }

    private static Entry readJson(byte[] bytes) {
        if (WebhookEvents.startsWithBom(bytes)) {
            return Entry.refused("Payload must not begin with a UTF-8 BOM (byte order mark)");
        }
        Optional<String> text = WebhookEvents.utf8Text(bytes);
        if (text.isPresent() && exceedsDepth(text.get())) {
            return Entry.refused("Data exceeds the maximum supported JSON nesting depth of " + MAX_JSON_DEPTH);
        }
        Optional<JsonNode> value = text.flatMap(WebhookEvents::parseText);
        if (value.isEmpty()) {
            return Entry.refused("Data is not valid JSON but contentType is " + JSON);
        }
        return new Entry(null, value.get(), text.get(), null, null, bytes.length);
    }

    /**
     * Whether the first value of the text nests deeper than AWS reads, found while its tokens are walked, so a value
     * that is never closed counts too. Text that breaks before it gets that deep does not.
     */
    static boolean exceedsDepth(String text) {
        int depth = 0;
        try (JsonParser parser = WebhookEvents.strictParser(text)) {
            for (JsonToken token = parser.nextToken(); token != null; token = parser.nextToken()) {
                if (token.isStructStart()) {
                    depth++;
                    if (depth > MAX_JSON_DEPTH) {
                        return true;
                    }
                } else if (token.isStructEnd()) {
                    depth--;
                }
                if (depth == 0) {
                    return false;
                }
            }
        } catch (JacksonException ignored) {
            // Text that is not JSON is refused as that by the parse that follows.
            return false;
        }
        return false;
    }

    /** The bytes of {@code Data} and the UTF-8 bytes of the metadata keys and values. */
    static long size(JsonNode entry) {
        return size(entry.get("Data").binaryValue(), metadata(entry));
    }

    static AwsException overTheSizeLimit() {
        return new AwsException("InvalidInputException",
                "Total size of the entries in the request is over the limit.", 400);
    }

    static long size(byte[] data, Map<String, String> metadata) {
        return data.length + metadataSize(metadata);
    }

    static long metadataSize(Map<String, String> metadata) {
        long size = 0;
        for (Map.Entry<String, String> field : metadata.entrySet()) {
            size += field.getKey().getBytes(StandardCharsets.UTF_8).length
                    + field.getValue().getBytes(StandardCharsets.UTF_8).length;
        }
        return size;
    }

    /** The hash of the data bytes and the metadata. Absent metadata differs from empty metadata. */
    static String contentHash(JsonNode entry) {
        JsonNode metadata = entry.path("Metadata");
        return WebhookEvents.contentHash(entry.get("Data").binaryValue(),
                metadata.isMissingNode() || metadata.isNull() ? null : metadata(entry));
    }

    /** The metadata in the order AWS delivers it, that of a default hash map. */
    static Map<String, String> metadata(JsonNode entry) {
        Map<String, String> copied = new HashMap<>();
        for (Map.Entry<String, JsonNode> field : entry.path("Metadata").properties()) {
            copied.put(field.getKey(), JsonNodes.asText(field.getValue()));
        }
        return copied;
    }

    static PublishedEvent event(Entry read, JsonNode entry, EventIds ids, Instant ingested, String eventId,
                                String sequenceNumber) {
        Map<String, String> afterIngestion = new LinkedHashMap<>();
        if (read.schemaId() != null) {
            afterIngestion.put("aws:SchemaId", read.schemaId());
            afterIngestion.put("aws:RegistryType", read.registryType());
        }
        return WebhookEvents.event(read.data(), read.rawData(), metadata(entry), ids,
                JsonNodes.asText(entry.path("SystemMetadata").path("ContentType")), afterIngestion, ingested,
                eventId, sequenceNumber);
    }
}
