package io.floci.aws.services.pi;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static io.floci.aws.services.pi.PiDimensions.invalid;

final class PiPagination {

    private PiPagination() {
    }

    static void orderedPage(Map<String, Object> response, String field, List<?> items, JsonNode request) {
        page(response, field, IntStream.range(0, items.size())
                .mapToObj(index -> new Item(new Key(index, 0, ""), items.get(index))).toList(), request);
    }

    static void page(Map<String, Object> response, String field, List<Item> items, JsonNode request) {
        int size = PiService.integer(request, "MaxResults", 25, 0, 25);
        if (size == 0) {
            size = 25;
        }
        ObjectNode fingerprintInput = ((ObjectNode) request).deepCopy();
        fingerprintInput.remove(List.of("NextToken", "MaxResults"));
        String prefix = PiDimensions.digest(field + canonical(fingerprintInput)).substring(0, 24) + "_";
        int from = 0;
        if (request.hasNonNull("NextToken")) {
            String token = request.get("NextToken").asString("");
            if (!token.startsWith(prefix)) {
                throw invalid("Invalid NextToken");
            }
            Key previous = Key.parse(token.substring(prefix.length()));
            while (from < items.size() && items.get(from).key().compareTo(previous) <= 0) {
                from++;
            }
        }
        int to = Math.min(from + size, items.size());
        response.put(field, items.subList(from, to).stream().map(Item::value).toList());
        if (to < items.size()) {
            response.put("NextToken", prefix + items.get(to - 1).key().token());
        }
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

    record Item(Key key, Object value) {}

    record Key(int query, long weight, String dimensions) implements Comparable<Key> {
        private static final Comparator<Key> ORDER = Comparator.comparingInt(Key::query)
                .thenComparing(Comparator.comparingLong(Key::weight).reversed()).thenComparing(Key::dimensions);

        @Override
        public int compareTo(Key other) {
            return ORDER.compare(this, other);
        }

        String token() {
            String encoded = Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(dimensions.getBytes(StandardCharsets.UTF_8));
            return query + ":" + weight + ":" + encoded;
        }

        static Key parse(String token) {
            String[] fields = token.split(":", 3);
            if (fields.length == 3) {
                try {
                    int query = Integer.parseInt(fields[0]);
                    long weight = Long.parseLong(fields[1]);
                    String dimensions = new String(Base64.getUrlDecoder().decode(fields[2]), StandardCharsets.UTF_8);
                    Key key = new Key(query, weight, dimensions);
                    if (query >= 0 && weight >= 0 && token.equals(key.token())) {
                        return key;
                    }
                } catch (IllegalArgumentException ignored) {
                    // All invalid cursor components get the same client error.
                }
            }
            throw invalid("Invalid NextToken");
        }
    }
}
