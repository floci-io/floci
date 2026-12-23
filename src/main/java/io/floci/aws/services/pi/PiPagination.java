package io.floci.aws.services.pi;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

import static io.floci.aws.services.pi.PiDimensions.invalid;

final class PiPagination {

    private static final int MAX_SNAPSHOTS = 1024;
    private static final long SNAPSHOT_TTL_NANOS = Duration.ofMinutes(5).toNanos();

    private final Map<String, Snapshot> snapshots = new LinkedHashMap<>();

    static void orderedPage(Map<String, Object> response, String field, List<?> items, JsonNode request) {
        String prefix = fingerprint(field, request) + "_";
        int from = 0;
        if (request.hasNonNull("NextToken")) {
            String token = request.get("NextToken").asString("");
            if (!token.startsWith(prefix)) {
                throw invalid("Invalid NextToken");
            }
            from = Math.min(position(token.substring(prefix.length())), items.size());
        }
        int to = Math.min(from + pageSize(request), items.size());
        response.put(field, items.subList(from, to));
        if (to < items.size()) {
            response.put("NextToken", prefix + to);
        }
    }

    RankedRequest rankedRequest(String field, JsonNode request, Scope scope) {
        int size = pageSize(request);
        String fingerprint = fingerprint(field, request);
        if (!request.hasNonNull("NextToken")) {
            return new RankedRequest(field, scope, fingerprint, size, null);
        }

        String[] token = request.get("NextToken").asString("").split(":", 2);
        if (token.length != 2) {
            throw invalid("Invalid NextToken");
        }
        Snapshot snapshot = find(token[0]);
        int index = position(token[1]);
        if (snapshot == null || !snapshot.scope().equals(scope) || !snapshot.fingerprint().equals(fingerprint)
                || index >= snapshot.order().size()) {
            throw invalid("Invalid NextToken");
        }
        List<String> remaining = snapshot.order().subList(index, snapshot.order().size());
        return new RankedRequest(field, scope, fingerprint, size,
                new Continuation(token[0], index, remaining, Set.copyOf(remaining)));
    }

    // Freeze the original selection and order, then use live values for surviving rows.
    void rankedPage(Map<String, Object> response, List<Item> items, RankedRequest request) {
        Continuation continuation = request.continuation();
        if (continuation == null) {
            int end = Math.min(request.size(), items.size());
            if (end < items.size()) {
                List<String> order = items.stream().map(item -> item.key().identity()).toList();
                String id = save(request.scope(), request.fingerprint(), order);
                response.put("NextToken", id + ":" + end);
            }
            response.put(request.field(), items.subList(0, end).stream().map(item -> item.value().get()).toList());
            return;
        }

        Map<String, Item> live = new HashMap<>();
        items.forEach(item -> live.put(item.key().identity(), item));
        List<Object> page = new ArrayList<>();
        int index = 0;
        while (index < continuation.order().size() && page.size() < request.size()) {
            Item item = live.get(continuation.order().get(index++));
            if (item != null) {
                page.add(item.value().get());
            }
        }
        response.put(request.field(), page);
        if (index < continuation.order().size()) {
            response.put("NextToken", continuation.id() + ":" + (continuation.start() + index));
        }
    }

    synchronized void clear() {
        snapshots.clear();
    }

    synchronized void purgeAccount(String accountId) {
        snapshots.values().removeIf(snapshot -> accountId.equals(snapshot.scope().account()));
    }

    private synchronized String save(Scope scope, String fingerprint, List<String> order) {
        long now = System.nanoTime();
        snapshots.values().removeIf(snapshot -> now - snapshot.createdAt() >= SNAPSHOT_TTL_NANOS);
        if (snapshots.size() >= MAX_SNAPSHOTS) {
            snapshots.remove(snapshots.keySet().iterator().next());
        }
        String id = UUID.randomUUID().toString();
        snapshots.put(id, new Snapshot(scope, fingerprint, order, now));
        return id;
    }

    private synchronized Snapshot find(String id) {
        Snapshot snapshot = snapshots.get(id);
        if (snapshot != null && System.nanoTime() - snapshot.createdAt() >= SNAPSHOT_TTL_NANOS) {
            snapshots.remove(id);
            return null;
        }
        return snapshot;
    }

    private static int pageSize(JsonNode request) {
        int size = PiService.integer(request, "MaxResults", 25, 0, 25);
        return size == 0 ? 25 : size;
    }

    private static int position(String value) {
        try {
            int index = Integer.parseInt(value);
            if (index > 0 && value.equals(Integer.toString(index))) {
                return index;
            }
        } catch (NumberFormatException ignored) {
            // All invalid positions get the same client error.
        }
        throw invalid("Invalid NextToken");
    }

    private static String fingerprint(String field, JsonNode request) {
        ObjectNode fingerprintInput = ((ObjectNode) request).deepCopy();
        fingerprintInput.remove(List.of("NextToken", "MaxResults"));
        return PiDimensions.digest(field + canonical(fingerprintInput)).substring(0, 24);
    }

    private static JsonNode canonical(JsonNode value) {
        if (value.isObject()) {
            ObjectNode sorted = JsonNodeFactory.instance.objectNode();
            value.properties().stream().sorted(Map.Entry.comparingByKey())
                    .forEach(entry -> sorted.set(entry.getKey(), canonical(entry.getValue())));
            return sorted;
        }
        if (value.isArray()) {
            ArrayNode array = JsonNodeFactory.instance.arrayNode();
            value.forEach(element -> array.add(canonical(element)));
            return array;
        }
        return value;
    }

    static String dimensionsKey(Map<String, String> dimensions) {
        ObjectNode sorted = JsonNodeFactory.instance.objectNode();
        dimensions.entrySet().stream().sorted(Map.Entry.comparingByKey())
                .forEach(entry -> sorted.put(entry.getKey(), entry.getValue()));
        return sorted.toString();
    }

    record Scope(String account, String region, String resource) {}

    record RankedRequest(String field, Scope scope, String fingerprint, int size, Continuation continuation) {
        boolean includes(Key key) {
            return continuation == null || continuation.identities().contains(key.identity());
        }
    }

    record Item(Key key, Supplier<Object> value) {}

    record Key(int query, long weight, String dimensions) implements Comparable<Key> {
        private static final Comparator<Key> ORDER = Comparator.comparingInt(Key::query)
                .thenComparing(Comparator.comparingLong(Key::weight).reversed()).thenComparing(Key::dimensions);

        @Override
        public int compareTo(Key other) {
            return ORDER.compare(this, other);
        }

        String identity() {
            return query + ":" + PiDimensions.digest(dimensions);
        }
    }

    private record Continuation(String id, int start, List<String> order, Set<String> identities) {}

    private record Snapshot(Scope scope, String fingerprint, List<String> order, long createdAt) {}
}
