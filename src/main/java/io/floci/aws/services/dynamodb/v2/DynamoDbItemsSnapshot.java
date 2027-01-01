package io.floci.aws.services.dynamodb.v2;

import tools.jackson.databind.JsonNode;

import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/** The items of a table by item key as they were at one point in time. An item is read when it is asked for. */
final class DynamoDbItemsSnapshot extends AbstractMap<String, JsonNode> {

    private final DynamoDbSortedPages<DynamoDbItemBlocks.Block[]>.Version pages;
    private final DynamoDbItemHome.Reader reader;

    DynamoDbItemsSnapshot(DynamoDbSortedPages<DynamoDbItemBlocks.Block[]>.Version pages,
                          DynamoDbItemHome.Reader reader) {
        this.pages = pages;
        this.reader = reader;
    }

    private DynamoDbItemBytes stored(Object itemKey) {
        long position = pages.get(DynamoDbItemKeyBytes.of((String) itemKey));
        return position == DynamoDbSortedPages.NONE ? null : reader.read(pages.blocks(), position);
    }

    @Override
    public JsonNode get(Object itemKey) {
        DynamoDbItemBytes item = stored(itemKey);
        return item == null ? null : item.read();
    }

    @Override
    public boolean containsKey(Object itemKey) {
        return stored(itemKey) != null;
    }

    /** The items between two positions, in the read direction from the first to the second. */
    Iterable<Map.Entry<String, JsonNode>> range(byte[] from, byte[] to, boolean forward) {
        DynamoDbItemHome.Reader ofPage = reader.ofPage();
        return pages.rows(from, to, forward, position -> entry(ofPage, position));
    }

    private Map.Entry<String, JsonNode> entry(DynamoDbItemHome.Reader reader, long position) {
        return new Row(reader.read(pages.blocks(), position).read(),
                () -> DynamoDbItemKeyBytes.text(DynamoDbItemBlocks.key(pages.blocks(), position, 0)));
    }

    @Override
    public Set<Map.Entry<String, JsonNode>> entrySet() {
        return new AbstractSet<>() {
            @Override
            public Iterator<Map.Entry<String, JsonNode>> iterator() {
                return range(null, null, true).iterator();
            }

            @Override
            public int size() {
                return pages.size();
            }
        };
    }

    /** An entry that builds the text of its key when it is first asked for it. Most readers want just the item. */
    static final class Row implements Map.Entry<String, JsonNode> {

        private final JsonNode item;
        private final Supplier<String> keyText;
        private String key;

        Row(JsonNode item, Supplier<String> keyText) {
            this.item = item;
            this.keyText = keyText;
        }

        @Override
        public String getKey() {
            if (key == null) {
                key = keyText.get();
            }
            return key;
        }

        @Override
        public JsonNode getValue() {
            return item;
        }

        @Override
        public JsonNode setValue(JsonNode value) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Map.Entry<?, ?> entry
                    && getKey().equals(entry.getKey()) && item.equals(entry.getValue());
        }

        @Override
        public int hashCode() {
            return getKey().hashCode() ^ item.hashCode();
        }
    }
}
