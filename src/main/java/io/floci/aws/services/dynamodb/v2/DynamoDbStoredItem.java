package io.floci.aws.services.dynamodb.v2;

import io.floci.aws.services.dynamodb.DynamoDbHeldItem;
import tools.jackson.core.JsonGenerator;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.json.UTF8JsonGenerator;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.SerializationContext;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.AbstractMap;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * An item as it is read from its table. It answers a read that returns the whole item with the stored bytes, finds
 * single attributes in them, and builds the tree of all its attributes only for a caller that needs them all. It is
 * read only: setting or removing an attribute throws.
 */
public final class DynamoDbStoredItem extends ObjectNode implements DynamoDbHeldItem {

    // A caller that asks for more attributes one by one gets them from the tree.
    private static final int SINGLE_READS = 4;

    private final Attributes attributes;

    DynamoDbStoredItem(DynamoDbItemBlocks.Item item) {
        this(new Attributes(item));
    }

    private DynamoDbStoredItem(Attributes attributes) {
        super(JsonNodeFactory.instance, attributes);
        this.attributes = attributes;
    }

    @Override
    public int storedSize() {
        return attributes.item.size();
    }

    /** The same item with bytes of its own. An item that is kept as it is keeps the whole block it is in. */
    @Override
    public JsonNode apart() {
        return new DynamoDbStoredItem(attributes.item.apart());
    }

    /** A plain tree, which its owner can change. */
    @Override
    public ObjectNode deepCopy() {
        return new ObjectNode(JsonNodeFactory.instance, attributes.item.attributes());
    }

    @Override
    public ObjectNode draft() {
        return new DynamoDbStoredItemDraft(parts(), storedSize());
    }

    @Override
    public ObjectNode only(Set<String> names) {
        return attributes.only(names);
    }

    /** The {@link DynamoDbStoredJson} of each attribute's value. */
    Map<String, Object> parts() {
        return attributes.item.parts();
    }

    /** How many bytes of blocks this item keeps in memory. */
    public int heldBytes() {
        return attributes.item.block().length();
    }

    @Override
    public void serialize(JsonGenerator generator, SerializationContext context) {
        if (generator instanceof UTF8JsonGenerator) {
            generator.writeRawValue(attributes.item.json());
        } else {
            // Somebody may keep an item that was written, so this must not leave a tree in it.
            try (JsonParser parser = attributes.item.parser()) {
                parser.nextToken();
                generator.copyCurrentStructure(parser);
            }
        }
    }

    /** Finds attributes when they are asked for. A stream record shares its item, so several threads can read it. */
    private static final class Attributes extends AbstractMap<String, JsonNode> {

        private final DynamoDbItemBlocks.Item item;
        private final Map<String, JsonNode> single = new HashMap<>(4);
        private int searches;
        private volatile Map<String, JsonNode> all;

        private Attributes(DynamoDbItemBlocks.Item item) {
            this.item = item;
        }

        private Map<String, JsonNode> all() {
            Map<String, JsonNode> tree = all;
            return tree != null ? tree : buildAll();
        }

        private synchronized Map<String, JsonNode> buildAll() {
            if (all == null) {
                Map<String, JsonNode> tree = item.attributes();
                single.forEach((name, value) -> {
                    if (value != null) {
                        tree.put(name, value);
                    }
                });
                all = tree;
            }
            return all;
        }

        @Override
        public JsonNode get(Object name) {
            Map<String, JsonNode> tree = all;
            return tree != null ? tree.get(name) : find(name, Set.of());
        }

        private synchronized ObjectNode only(Set<String> names) {
            ObjectNode result = JsonNodeFactory.instance.objectNode();
            for (String name : names) {
                JsonNode value = find(name, names);
                if (value != null) {
                    result.set(name, value);
                }
            }
            return result;
        }

        /**
         * Finds an attribute.
         *
         * @param wanted all attributes the caller is going to ask for, or none. The first one that needs a search finds
         *               them all, so the others need none.
         */
        private synchronized JsonNode find(Object name, Set<String> wanted) {
            if (all == null && single.containsKey(name)) {
                return single.get(name);
            }
            if (all == null && name instanceof String keyName && item.block().keyNames().contains(keyName)) {
                JsonNode key = item.key(keyName);
                single.put(keyName, key);
                return key;
            }
            if (all != null || wanted.isEmpty() && ++searches > SINGLE_READS) {
                return all().get(name);
            }
            if (wanted.isEmpty()) {
                search(Collections.singleton(name));
            } else {
                Set<Object> unknown = new HashSet<>(wanted);
                unknown.removeAll(single.keySet());
                search(unknown);
            }
            return single.get(name);
        }

        /** Reads the values of these attributes and skips the others. It ends with the last one it looks for. */
        private void search(Set<?> names) {
            int left = names.size();
            try (JsonParser parser = item.parser()) {
                parser.nextToken();
                while (0 < left && parser.nextToken() == JsonToken.PROPERTY_NAME) {
                    String name = parser.currentName();
                    parser.nextToken();
                    if (names.contains(name)) {
                        single.put(name, parser.readValueAsTree());
                        left--;
                    } else {
                        parser.skipChildren();
                    }
                }
            }
            names.forEach(name -> single.putIfAbsent((String) name, null));
        }

        @Override
        public boolean containsKey(Object name) {
            return get(name) != null;
        }

        @Override
        public boolean isEmpty() {
            Map<String, JsonNode> tree = all;
            return tree == null ? item.length() == "{}".length() : tree.isEmpty();
        }

        @Override
        public int size() {
            return all().size();
        }

        @Override
        public Set<Entry<String, JsonNode>> entrySet() {
            return Collections.unmodifiableMap(all()).entrySet();
        }
    }
}
