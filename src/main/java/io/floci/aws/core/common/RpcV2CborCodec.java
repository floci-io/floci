package io.floci.aws.core.common;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.node.StringNode;
import tools.jackson.dataformat.cbor.CBORGenerator;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

/** Converts only members whose wire types are identified by the vendored operation model. */
final class RpcV2CborCodec {

    private static final ObjectMapper CBOR = JacksonConfig.cborMapper();
    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();
    private final JsonNode metadata;

    private RpcV2CborCodec(JsonNode metadata) {
        this.metadata = metadata.deepCopy();
    }

    static RpcV2CborCodec load() {
        return VendoredResources.read("aws/rpcv2-cbor-shapes.json", "RPC v2 CBOR wire model",
                in -> parse(JacksonConfig.jsonMapper().readTree(in)));
    }

    static RpcV2CborCodec parse(JsonNode metadata) {
        return new RpcV2CborCodec(metadata);
    }

    boolean supports(String serviceId) {
        return metadata.path("aliases").has(serviceId);
    }

    boolean hasOutput(String serviceId, String operation) {
        return JsonNodes.asBoolean(service(serviceId).path("operations").path(operation).path("hasOutput"), true);
    }

    JsonNode decodeRequest(String serviceId, String operation, JsonNode body) {
        JsonNode service = service(serviceId);
        String root = JsonNodes.asText(service.path("operations").path(operation).path("input"), null);
        return decode(service, root, body, null);
    }

    byte[] encodeResponse(String serviceId, String operation, JsonNode body) throws IOException {
        JsonNode service = service(serviceId);
        String root = JsonNodes.asText(service.path("operations").path(operation).path("output"), null);
        return encode(service, root, body);
    }

    /** Reframes JSON handler events with CBOR payloads, preserving their event names and order. */
    byte[] encodeEventStream(String serviceId, String operation, byte[] frames) throws IOException {
        JsonNode service = service(serviceId);
        JsonNode model = service.path("operations").path(operation);
        JsonNode events = shape(service, JsonNodes.asText(model.path("eventStream"), null));
        ByteBuffer input = ByteBuffer.wrap(frames);
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        while (input.hasRemaining()) {
            int start = input.position();
            if (input.remaining() < 16) {
                throw new IOException("Incomplete handler event-stream frame");
            }
            int length = input.getInt();
            int headerLength = input.getInt();
            input.getInt(); // The encoder replaces the prelude checksum along with the payload.
            if (length < 16 || length > frames.length - start || headerLength < 0 || headerLength > length - 16) {
                throw new IOException("Invalid handler event-stream frame length");
            }
            int headerEnd = input.position() + headerLength;
            LinkedHashMap<String, String> headers = new LinkedHashMap<>();
            while (input.position() < headerEnd) {
                String name = frameText(input, Byte.toUnsignedInt(input.get()), headerEnd);
                if (headerEnd - input.position() < 3 || input.get() != 7) {
                    throw new IOException("Handler event-stream headers must be strings");
                }
                int valueLength = Short.toUnsignedInt(input.getShort());
                headers.put(name, frameText(input, valueLength, headerEnd));
            }
            byte[] payload = new byte[length - headerLength - 16];
            input.get(payload);
            input.getInt(); // The encoder also replaces the message checksum.
            String type = headers.getOrDefault(":event-type", headers.get(":exception-type"));
            String root = "initial-response".equals(type) ? JsonNodes.asText(model.path("output"), null)
                    : JsonNodes.asText(events.path("members").path(type == null ? "" : type).path("shape"), null);
            if (!"application/json".equals(headers.get(":content-type"))) {
                throw new IOException("Handler event-stream payload must be JSON");
            }
            headers.put(":content-type", "application/cbor");
            output.write(AwsEventStreamEncoder.encodeMessage(headers, encode(service, root, JSON.readTree(payload))));
        }
        return output.toByteArray();
    }

    private static String frameText(ByteBuffer input, int length, int end) throws IOException {
        if (length > end - input.position()) {
            throw new IOException("Invalid handler event-stream header length");
        }
        byte[] bytes = new byte[length];
        input.get(bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private byte[] encode(JsonNode service, String root, JsonNode body) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (CBORGenerator generator = (CBORGenerator) CBOR.createGenerator(bytes)) {
            encode(generator, service, root, body, null);
        }
        return bytes.toByteArray();
    }

    private JsonNode service(String serviceId) {
        String name = JsonNodes.asText(metadata.path("aliases").path(serviceId), "");
        return metadata.path("services").path(name);
    }

    private JsonNode decode(JsonNode service, String name, JsonNode value, String formatOverride) {
        if (value == null || value.isNull()) {
            return value;
        }
        JsonNode shape = shape(service, name);
        return switch (JsonNodes.asText(shape.path("type"))) {
            case "blob" -> {
                if (!value.isBinary()) {
                    throw serialization("A CBOR blob must be a byte string");
                }
                try {
                    yield StringNode.valueOf(Base64.getEncoder().encodeToString(value.binaryValue()));
                } catch (JacksonException e) {
                    throw serialization("Could not decode a CBOR byte string");
                }
            }
            case "timestamp" -> {
                if (!value.isNumber()) {
                    throw serialization("A CBOR timestamp must contain epoch seconds");
                }
                String format = timestampFormat(service, shape, formatOverride);
                yield switch (format) {
                    case "iso8601" -> StringNode.valueOf(instant(JsonNodes.decimalValue(value)).toString());
                    case "rfc822" -> StringNode.valueOf(DateTimeFormatter.RFC_1123_DATE_TIME
                            .format(instant(JsonNodes.decimalValue(value)).atZone(ZoneOffset.UTC)));
                    default -> value;
                };
            }
            case "structure" -> {
                if (!value.isObject()) {
                    yield value.deepCopy();
                }
                ObjectNode result = (ObjectNode) value.deepCopy();
                for (Map.Entry<String, JsonNode> member : shape.path("members").properties()) {
                    JsonNode child = value.get(member.getKey());
                    if (child == null) {
                        continue;
                    }
                    JsonNode spec = member.getValue();
                    String jsonName = JsonNodes.asText(spec.path("jsonName"), member.getKey());
                    result.remove(member.getKey());
                    result.set(jsonName, decode(service, JsonNodes.asText(spec.path("shape"), null), child,
                            JsonNodes.asText(spec.path("timestampFormat"), null)));
                }
                yield result;
            }
            case "list" -> {
                if (!value.isArray()) {
                    yield value.deepCopy();
                }
                ArrayNode result = CBOR.createArrayNode();
                for (JsonNode child : value) {
                    result.add(decode(service, JsonNodes.asText(shape.path("member"), null), child, formatOverride));
                }
                yield result;
            }
            case "map" -> {
                if (!value.isObject()) {
                    yield value.deepCopy();
                }
                ObjectNode result = CBOR.createObjectNode();
                for (Map.Entry<String, JsonNode> entry : value.properties()) {
                    result.set(entry.getKey(), decode(service, JsonNodes.asText(shape.path("value"), null), entry.getValue(),
                            formatOverride));
                }
                yield result;
            }
            default -> value.deepCopy();
        };
    }

    private void encode(CBORGenerator generator, JsonNode service, String name, JsonNode value,
            String formatOverride) throws IOException {
        JsonNode shape = shape(service, name);
        if (value == null || value.isNull()) {
            generator.writeNull();
        } else if ("blob".equals(JsonNodes.asText(shape.path("type")))) {
            generator.writeBinary(value.isBinary() ? value.binaryValue() : Base64.getDecoder().decode(JsonNodes.asText(value)));
        } else if ("timestamp".equals(JsonNodes.asText(shape.path("type")))) {
            BigDecimal seconds;
            if (value.isNumber()) {
                seconds = value.decimalValue();
            } else {
                Instant timestamp = "rfc822".equals(timestampFormat(service, shape, formatOverride))
                        ? ZonedDateTime.parse(JsonNodes.asText(value), DateTimeFormatter.RFC_1123_DATE_TIME).toInstant()
                        : Instant.parse(JsonNodes.asText(value));
                seconds = BigDecimal.valueOf(timestamp.getEpochSecond())
                        .add(BigDecimal.valueOf(timestamp.getNano(), 9));
            }
            writeTimestamp(generator, seconds);
        } else if ("structure".equals(JsonNodes.asText(shape.path("type"))) && value.isObject()) {
            generator.writeStartObject();
            for (Map.Entry<String, JsonNode> field : value.properties()) {
                Map.Entry<String, JsonNode> member = jsonMember(shape, field.getKey());
                generator.writeName(member == null ? field.getKey() : member.getKey());
                JsonNode spec = member == null ? CBOR.nullNode() : member.getValue();
                encode(generator, service, JsonNodes.asText(spec.path("shape"), null), field.getValue(),
                        JsonNodes.asText(spec.path("timestampFormat"), null));
            }
            generator.writeEndObject();
        } else if ("list".equals(JsonNodes.asText(shape.path("type"))) && value.isArray()) {
            generator.writeStartArray();
            for (JsonNode child : value) {
                encode(generator, service, JsonNodes.asText(shape.path("member"), null), child, formatOverride);
            }
            generator.writeEndArray();
        } else if ("map".equals(JsonNodes.asText(shape.path("type"))) && value.isObject()) {
            generator.writeStartObject();
            for (Map.Entry<String, JsonNode> field : value.properties()) {
                generator.writeName(field.getKey());
                encode(generator, service, JsonNodes.asText(shape.path("value"), null), field.getValue(), formatOverride);
            }
            generator.writeEndObject();
        } else {
            generator.writeTree(value);
        }
    }

    static void writeTimestamp(CBORGenerator generator, BigDecimal epochSeconds) {
        generator.writeTag(1);
        if (epochSeconds.stripTrailingZeros().scale() <= 0) {
            generator.writeNumber(epochSeconds.longValueExact());
        } else {
            generator.writeNumber(epochSeconds.doubleValue());
        }
    }

    private static JsonNode shape(JsonNode service, String name) {
        return service.path("shapes").path(name == null ? "" : name);
    }

    private static Map.Entry<String, JsonNode> jsonMember(JsonNode shape, String jsonName) {
        for (Map.Entry<String, JsonNode> member : shape.path("members").properties()) {
            if (jsonName.equals(JsonNodes.asText(member.getValue().path("jsonName"), member.getKey()))) {
                return member;
            }
        }
        return null;
    }

    private static String timestampFormat(JsonNode service, JsonNode shape, String override) {
        return override != null ? override
                : JsonNodes.asText(shape.path("timestampFormat"), JsonNodes.asText(service.path("timestampFormat"), "unixTimestamp"));
    }

    private static Instant instant(BigDecimal seconds) {
        try {
            BigDecimal integral = seconds.setScale(0, RoundingMode.DOWN);
            long nanos = seconds.subtract(integral).movePointRight(9).longValue();
            return Instant.ofEpochSecond(integral.longValueExact(), nanos);
        } catch (ArithmeticException | DateTimeException e) {
            throw serialization("CBOR timestamp is outside the supported range");
        }
    }

    private static AwsException serialization(String message) {
        return new AwsException("SerializationException", message, 400);
    }
}
