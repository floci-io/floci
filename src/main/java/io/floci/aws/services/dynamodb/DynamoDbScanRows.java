package io.floci.aws.services.dynamodb;

import tools.jackson.databind.JsonNode;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentSkipListMap;

/** The items of a table or index in the order a Scan reads them: by the hash of the partition key, then by key order. */
final class DynamoDbScanRows implements Iterator<DynamoDbScanRows.Row> {

    record Row(String hash, JsonNode item) {
    }

    private final Iterator<Map.Entry<String, List<JsonNode>>> partitions;
    private final List<String> indexKeys;
    private final Comparator<JsonNode> order;
    private final JsonNode exclusiveStartKey;
    private final String startHash;
    private final Deque<Row> ready = new ArrayDeque<>();

    private DynamoDbScanRows(Iterator<Map.Entry<String, List<JsonNode>>> partitions, DynamoDbAccessPath accessPath,
                             Comparator<JsonNode> order, JsonNode exclusiveStartKey, String startHash) {
        this.partitions = partitions;
        this.indexKeys = List.copyOf(accessPath.keyAttributeNames());
        this.order = order;
        this.exclusiveStartKey = exclusiveStartKey;
        this.startHash = startHash;
    }

    static Iterator<Row> of(ConcurrentSkipListMap<String, JsonNode> items, DynamoDbAccessPath accessPath,
                            Comparator<JsonNode> order, String firstHash, String lastHash,
                            JsonNode exclusiveStartKey, String startItemKey) {
        if (!accessPath.isIndex()) {
            return walkedInItemKeyOrder(items, startItemKey == null ? firstHash : startItemKey, lastHash);
        }
        String startHash = exclusiveStartKey == null
                ? null : DynamoDbKeyHash.hex(exclusiveStartKey, accessPath.partitionKeyNames());
        String from = startHash == null ? firstHash : startHash;
        return new DynamoDbScanRows(accessPath.isGlobalSecondaryIndex()
                ? groupedByHash(items, accessPath, from, lastHash) : walkedInKeyOrder(items, from, lastHash),
                accessPath, order, exclusiveStartKey, startHash);
    }

    @Override
    public boolean hasNext() {
        while (ready.isEmpty() && partitions.hasNext()) {
            Map.Entry<String, List<JsonNode>> partition = partitions.next();
            String hash = partition.getKey();
            boolean holdsStart = hash.equals(startHash);
            List<JsonNode> rows = new ArrayList<>(partition.getValue().size());
            for (JsonNode item : partition.getValue()) {
                if (inIndex(item) && (!holdsStart || 0 < order.compare(item, exclusiveStartKey))) {
                    rows.add(item);
                }
            }
            if (1 < rows.size()) {
                rows.sort(order);
            }
            for (JsonNode item : rows) {
                ready.add(new Row(hash, item));
            }
        }
        return !ready.isEmpty();
    }

    private boolean inIndex(JsonNode item) {
        for (String key : indexKeys) {
            if (!DynamoDbService.hasNonNullAttribute(item, key)) {
                return false;
            }
        }
        return true;
    }

    @Override
    public Row next() {
        if (!hasNext()) {
            throw new NoSuchElementException();
        }
        return ready.poll();
    }

    private static Iterator<Row> walkedInItemKeyOrder(ConcurrentSkipListMap<String, JsonNode> items,
                                                      String after, String lastHash) {
        Iterator<Map.Entry<String, JsonNode>> entries = items.tailMap(after, false).entrySet().iterator();
        return new Iterator<>() {
            private Map.Entry<String, JsonNode> pending = entries.hasNext() ? entries.next() : null;

            @Override
            public boolean hasNext() {
                return pending != null && hashOf(pending).compareTo(lastHash) <= 0;
            }

            @Override
            public Row next() {
                if (!hasNext()) {
                    throw new NoSuchElementException();
                }
                Row row = new Row(hashOf(pending), pending.getValue());
                pending = entries.hasNext() ? entries.next() : null;
                return row;
            }
        };
    }

    // The item map keys start with the hash, so one partition after the other is read as the walk goes on.
    private static Iterator<Map.Entry<String, List<JsonNode>>> walkedInKeyOrder(
            ConcurrentSkipListMap<String, JsonNode> items, String firstHash, String lastHash) {
        Iterator<Map.Entry<String, JsonNode>> entries = items.tailMap(firstHash, true).entrySet().iterator();
        return new Iterator<>() {
            private Map.Entry<String, JsonNode> pending = entries.hasNext() ? entries.next() : null;

            @Override
            public boolean hasNext() {
                return pending != null && hashOf(pending).compareTo(lastHash) <= 0;
            }

            @Override
            public Map.Entry<String, List<JsonNode>> next() {
                if (!hasNext()) {
                    throw new NoSuchElementException();
                }
                String hash = hashOf(pending);
                List<JsonNode> partition = new ArrayList<>();
                while (pending != null && hashOf(pending).equals(hash)) {
                    partition.add(pending.getValue());
                    pending = entries.hasNext() ? entries.next() : null;
                }
                return Map.entry(hash, partition);
            }
        };
    }

    private static String hashOf(Map.Entry<String, JsonNode> entry) {
        return entry.getKey().substring(0, DynamoDbKeyHash.HEX_LENGTH);
    }

    private static Iterator<Map.Entry<String, List<JsonNode>>> groupedByHash(
            ConcurrentSkipListMap<String, JsonNode> items, DynamoDbAccessPath accessPath,
            String firstHash, String lastHash) {
        List<String> keyNames = accessPath.partitionKeyNames();
        Map<List<JsonNode>, List<JsonNode>> byPartitionKey = new HashMap<>();
        for (JsonNode item : items.values()) {
            List<JsonNode> partitionKey = new ArrayList<>(keyNames.size());
            for (String name : keyNames) {
                JsonNode value = item.get(name);
                if (value != null) {
                    partitionKey.add(value);
                }
            }
            if (partitionKey.size() == keyNames.size()) {
                byPartitionKey.computeIfAbsent(partitionKey, ignored -> new ArrayList<>()).add(item);
            }
        }
        TreeMap<String, List<JsonNode>> byHash = new TreeMap<>();
        for (List<JsonNode> group : byPartitionKey.values()) {
            String hash = DynamoDbKeyHash.hex(group.getFirst(), keyNames);
            if (0 <= hash.compareTo(firstHash) && hash.compareTo(lastHash) <= 0) {
                byHash.computeIfAbsent(hash, ignored -> new ArrayList<>()).addAll(group);
            }
        }
        return byHash.entrySet().iterator();
    }
}
