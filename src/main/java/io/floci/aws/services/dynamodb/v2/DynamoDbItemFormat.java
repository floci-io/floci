package io.floci.aws.services.dynamodb.v2;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.dynamodb.DynamoDbItemSize;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonGenerator;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.json.JsonWriteFeature;
import tools.jackson.databind.JacksonSerializable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.SerializationContext;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.jsontype.TypeSerializer;
import tools.jackson.databind.node.JsonNodeFactory;

import java.io.ByteArrayOutputStream;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;

/**
 * The bytes of an item in memory: its JSON, and behind it where the value of each key attribute starts and how long
 * it is, so that an index reads a key without the rest of the item. The names of the key attributes are not in the
 * bytes, so whoever keeps the bytes keeps the names too.
 */
final class DynamoDbItemFormat {

    // The bytes go into answers and exports as they are, so characters above U+FFFF are UTF-8 too.
    private static final JsonMapper JSON = JacksonConfig.jsonMapperBuilder()
            .enable(JsonWriteFeature.COMBINE_UNICODE_SURROGATES_IN_UTF8).build();
    private static final VarHandle POSITION =
            MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.LITTLE_ENDIAN);
    private static final int KEY_LENGTH = 2 * Integer.BYTES;
    private static final JsonMapper ESCAPING_JSON =
            JSON.rebuild().enable(JsonWriteFeature.ESCAPE_NON_ASCII).build();

    private DynamoDbItemFormat() {
    }

    /** The bytes of an item and of its key positions, as one array. */
    record Encoded(byte[] bytes, int length, int size) {
    }

    static Encoded encode(JsonNode item, List<String> keyNames) {
        int size = DynamoDbItemSize.calculateItemSize(item);
        try {
            return encode(JSON, item, keyNames, size);
        } catch (JacksonException e) {
            // A surrogate without its pair has no UTF-8 form, but it has an escaped one.
            return encode(ESCAPING_JSON, item, keyNames, size);
        }
    }

    private static Encoded encode(JsonMapper mapper, JsonNode item, List<String> keyNames, int size) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(size + 512);
        byte[] positions = new byte[keyNames.size() * KEY_LENGTH];
        mapper.writeValue(out, new JacksonSerializable.Base() {
            @Override
            public void serialize(JsonGenerator generator, SerializationContext context) {
                generator.writeStartObject();
                forEachPart(item, (name, value) -> {
                    generator.writeName(name);
                    // The generator writes the colon together with the value.
                    int start = out.size() + generator.streamWriteOutputBuffered() + 1;
                    if (value instanceof DynamoDbStoredJson stored) {
                        generator.writeRawValue(stored);
                    } else {
                        ((JsonNode) value).serialize(generator, context);
                    }
                    int key = keyNames.indexOf(name);
                    if (key >= 0) {
                        int end = out.size() + generator.streamWriteOutputBuffered();
                        POSITION.set(positions, key * KEY_LENGTH, start);
                        POSITION.set(positions, key * KEY_LENGTH + Integer.BYTES, end - start);
                    }
                });
                generator.writeEndObject();
            }

            @Override
            public void serializeWithType(JsonGenerator generator, SerializationContext context,
                                          TypeSerializer type) {
                serialize(generator, context);
            }
        });
        int length = out.size();
        out.writeBytes(positions);
        return new Encoded(out.toByteArray(), length, size);
    }

    /** Each attribute with its value, which is the {@link DynamoDbStoredJson} of a value that is already stored. */
    private static void forEachPart(JsonNode item, BiConsumer<String, Object> action) {
        switch (item) {
            case DynamoDbStoredItem stored -> stored.parts().forEach(action);
            case DynamoDbStoredItemDraft draft -> draft.parts().forEach(action);
            default -> item.forEachEntry(action);
        }
    }

    /** The {@link DynamoDbStoredJson} of each attribute's value. Finds them without reading the values. */
    static Map<String, Object> parts(byte[] bytes, int offset, int length) {
        Map<String, Object> parts = new LinkedHashMap<>();
        try (JsonParser parser = parser(bytes, offset, length)) {
            parser.nextToken();
            while (parser.nextToken() == JsonToken.PROPERTY_NAME) {
                String name = parser.currentName();
                parser.nextToken();
                int start = (int) parser.currentTokenLocation().getByteOffset();
                parser.skipChildren();
                // The parser reads a text only when it has to, and until then its end is not known.
                parser.finishToken();
                int end = (int) parser.currentLocation().getByteOffset();
                parts.put(name, new DynamoDbStoredJson(bytes, offset + start, end - start));
            }
        }
        return parts;
    }

    static int lengthWithKeys(int length, int keys) {
        return length + keys * KEY_LENGTH;
    }

    static JsonParser parser(byte[] bytes, int offset, int length) {
        return JSON.createParser(bytes, offset, length);
    }

    static Map<String, JsonNode> attributes(byte[] bytes, int offset, int length) {
        Map<String, JsonNode> attributes = new LinkedHashMap<>();
        JSON.readTree(bytes, offset, length).forEachEntry(attributes::put);
        return attributes;
    }

    /**
     * The value of a key attribute, or null when the item does not have it.
     *
     * @param key the position of its name in the names the item was encoded with
     */
    static JsonNode key(byte[] bytes, int offset, int length, int key) {
        int at = lengthWithKeys(offset + length, key);
        int valueLength = (int) POSITION.get(bytes, at + Integer.BYTES);
        return valueLength == 0 ? null : value(bytes, offset + (int) POSITION.get(bytes, at), valueLength);
    }

    /** Reads an attribute value. Most keys are one text without an escape, which needs no parser. */
    static JsonNode value(byte[] bytes, int from, int length) {
        // {"S":"text"}
        int text = from + "{'S':'".length();
        int end = from + length - "'}".length();
        if (text <= end && bytes[from] == '{' && bytes[from + 2] != '"' && bytes[from + 3] == '"' && bytes[from + 5] == '"'
                && bytes[end] == '"') {
            int at = text;
            while (at < end && bytes[at] != '"' && bytes[at] != '\\') {
                at++;
            }
            if (at == end) {
                return JsonNodeFactory.instance.objectNode().put(String.valueOf((char) bytes[from + 2]),
                        new String(bytes, text, end - text, StandardCharsets.UTF_8));
            }
        }
        return JSON.readTree(bytes, from, length);
    }
}
