package io.floci.aws.services.dynamodb.v2;

import io.floci.aws.services.dynamodb.DynamoDbItemDraft;
import io.floci.aws.services.dynamodb.DynamoDbItemSize;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.AbstractMap;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * A stored item while an update changes it. Each attribute is a piece of the stored bytes until it is read or set.
 * From then on it is a tree, because whoever reads a value can change it in place. {@link DynamoDbItemFormat} writes
 * the pieces that are left as they are. Only the thread of the update uses it.
 */
final class DynamoDbStoredItemDraft extends ObjectNode implements DynamoDbItemDraft {

    private final Attributes attributes;

    /** @param parts the {@link DynamoDbStoredJson} of each attribute's value. The draft keeps and changes this map. */
    DynamoDbStoredItemDraft(Map<String, Object> parts, int storedSize) {
        this(new Attributes(parts, storedSize));
    }

    private DynamoDbStoredItemDraft(Attributes attributes) {
        super(JsonNodeFactory.instance, attributes);
        this.attributes = attributes;
    }

    /** Each attribute in its order: the {@link DynamoDbStoredJson} of a value nobody asked for, or a tree. */
    Map<String, Object> parts() {
        return attributes.parts;
    }

    @Override
    public ObjectNode changed() {
        ObjectNode changed = JsonNodeFactory.instance.objectNode();
        attributes.parts.forEach((name, part) -> {
            if (part instanceof JsonNode value) {
                changed.set(name, value);
            }
        });
        return changed;
    }

    @Override
    public int itemSize() {
        int size = attributes.untouchedSize;
        for (Map.Entry<String, Object> part : attributes.parts.entrySet()) {
            if (part.getValue() instanceof JsonNode value) {
                size += DynamoDbItemSize.attributeSize(part.getKey(), value);
            }
        }
        return size;
    }

    /** The one of a tree would read the value. */
    @Override
    public boolean has(String name) {
        return attributes.containsKey(name);
    }

    private static final class Attributes extends AbstractMap<String, JsonNode> {

        private final Map<String, Object> parts;
        private int untouchedSize;

        private Attributes(Map<String, Object> parts, int storedSize) {
            this.parts = parts;
            this.untouchedSize = storedSize;
        }

        @Override
        public JsonNode get(Object name) {
            Object part = parts.get(name);
            if (part instanceof DynamoDbStoredJson stored) {
                JsonNode value = stored.value();
                untouchedSize -= DynamoDbItemSize.attributeSize((String) name, value);
                parts.put((String) name, value);
                return value;
            }
            return (JsonNode) part;
        }

        /** As {@link #remove}, it has to read the value that goes: only {@link #get} takes it out of untouchedSize. */
        @Override
        public JsonNode put(String name, JsonNode value) {
            JsonNode before = get(name);
            parts.put(name, value);
            return before;
        }

        @Override
        public JsonNode remove(Object name) {
            JsonNode before = get(name);
            parts.remove(name);
            return before;
        }

        @Override
        public boolean containsKey(Object name) {
            return parts.containsKey(name);
        }

        @Override
        public int size() {
            return parts.size();
        }

        /** Reads all attributes, so that each entry has its value. The entries are read only. */
        @Override
        public Set<Entry<String, JsonNode>> entrySet() {
            Map<String, JsonNode> values = LinkedHashMap.newLinkedHashMap(parts.size());
            parts.keySet().forEach(name -> values.put(name, get(name)));
            return Collections.unmodifiableMap(values).entrySet();
        }
    }
}
