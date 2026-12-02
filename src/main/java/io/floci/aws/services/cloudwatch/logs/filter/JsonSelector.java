package io.floci.aws.services.cloudwatch.logs.filter;

import io.floci.aws.core.common.JsonNodes;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;

/**
 * A property selector of a JSON pattern: {@code $} followed by {@code .name}, {@code [index]},
 * the wildcard {@code .*} or {@code [*]} for every field or element, and {@code ['name.with.dots']}
 * for a property a dot could not name. Resolving it against a document yields the nodes it points
 * at, several when a wildcard is used.
 */
final class JsonSelector {

    private static final String SELECTOR_END = " \t\r\n=!<>)}&|,";

    /** AWS's quota on wildcards in one property selector. */
    private static final int MAX_WILDCARDS = 1;

    private sealed interface Segment permits Name, Index, Wildcard {}

    private record Name(String name) implements Segment {}

    private record Index(int index) implements Segment {}

    private record Wildcard() implements Segment {}

    private final String text;
    private final List<Segment> segments;
    private final int wildcards;

    private JsonSelector(String text, List<Segment> segments) {
        this.text = text;
        this.segments = segments;
        this.wildcards = (int) segments.stream().filter(Wildcard.class::isInstance).count();
    }

    /** Reads the selector at the cursor, which must start with {@code $}. */
    static JsonSelector read(PatternCursor cursor) {
        cursor.skipWhitespace();
        if (cursor.peek() != '$') {
            throw cursor.error("expected a property selector starting with '$'");
        }
        StringBuilder text = new StringBuilder("$");
        cursor.next();
        if (cursor.peek() != '.') {
            throw cursor.error("expected '.' after '$'");
        }
        List<Segment> segments = new ArrayList<>();
        while (!cursor.atEnd() && SELECTOR_END.indexOf(cursor.peek()) < 0) {
            char c = cursor.next();
            text.append(c);
            if (c == '.') {
                if (cursor.peek() == '[') {
                    continue;
                }
                segments.add(readName(cursor, text));
            } else if (c == '[') {
                segments.add(readBracket(cursor, text));
            } else {
                throw cursor.error("unexpected '" + c + "' in a property selector");
            }
        }
        JsonSelector selector = new JsonSelector(text.toString(), List.copyOf(segments));
        if (segments.isEmpty()) {
            throw cursor.error("expected a property name");
        }
        if (selector.wildcards() > MAX_WILDCARDS) {
            throw cursor.error("at most " + MAX_WILDCARDS + " wildcard is allowed in a property selector");
        }
        return selector;
    }

    /** Parses a whole reference such as {@code $.latency}, or returns null when it is not a selector. */
    static JsonSelector parse(String reference) {
        if (reference == null || !reference.startsWith("$.")) {
            return null;
        }
        try {
            PatternCursor cursor = new PatternCursor(reference);
            JsonSelector selector = read(cursor);
            return cursor.atEnd() ? selector : null;
        } catch (FilterPatternException e) {
            return null;
        }
    }

    private static Segment readName(PatternCursor cursor, StringBuilder text) {
        if (cursor.peek() == '*') {
            text.append(cursor.next());
            return new Wildcard();
        }
        StringBuilder name = new StringBuilder();
        while (!cursor.atEnd() && (Character.isLetterOrDigit(cursor.peek()) || cursor.peek() == '_'
                || cursor.peek() == '-')) {
            name.append(cursor.next());
        }
        if (name.isEmpty()) {
            throw cursor.error("expected a property name after '.'");
        }
        text.append(name);
        return new Name(name.toString());
    }

    private static Segment readBracket(PatternCursor cursor, StringBuilder text) {
        Segment segment;
        if (cursor.peek() == '\'') {
            segment = readQuotedPropertyName(cursor, text);
        } else if (cursor.peek() == '*') {
            text.append(cursor.next());
            segment = new Wildcard();
        } else {
            segment = readArrayIndex(cursor, text);
        }
        if (cursor.peek() != ']') {
            throw cursor.error("expected ']'");
        }
        text.append(cursor.next());
        return segment;
    }

    private static Segment readQuotedPropertyName(PatternCursor cursor, StringBuilder text) {
        char quote = cursor.next();
        StringBuilder name = new StringBuilder();
        while (!cursor.atEnd() && cursor.peek() != quote) {
            name.append(cursor.next());
        }
        if (cursor.atEnd()) {
            throw cursor.error("unterminated quoted property name");
        }
        cursor.next();
        text.append(quote).append(name).append(quote);
        return new Name(name.toString());
    }

    private static Segment readArrayIndex(PatternCursor cursor, StringBuilder text) {
        StringBuilder digits = new StringBuilder();
        while (!cursor.atEnd() && Character.isDigit(cursor.peek())) {
            digits.append(cursor.next());
        }
        if (digits.isEmpty()) {
            throw cursor.error("expected an array index, '*' or a quoted property name inside '[ ]'");
        }
        text.append(digits);
        try {
            return new Index(Integer.parseInt(digits.toString()));
        } catch (NumberFormatException e) {
            throw cursor.error("array index " + digits + " is too large");
        }
    }

    String text() {
        return text;
    }

    /** How many {@code .*} or {@code [*]} the selector holds, for the quota. */
    int wildcards() {
        return wildcards;
    }

    /** The nodes the selector points at in {@code root}; empty when the path is absent. */
    List<JsonNode> resolve(JsonNode root) {
        List<JsonNode> current = List.of(root);
        for (Segment segment : segments) {
            current = advance(current, segment);
            if (current.isEmpty()) {
                return current;
            }
        }
        return current;
    }

    boolean wildcardParentExists(JsonNode root) {
        List<JsonNode> current = List.of(root);
        for (Segment segment : segments) {
            if (segment instanceof Wildcard) {
                return !current.isEmpty();
            }
            current = advance(current, segment);
        }
        return false;
    }

    private static List<JsonNode> advance(List<JsonNode> current, Segment segment) {
        List<JsonNode> next = new ArrayList<>();
        for (JsonNode node : current) {
            step(node, segment, next);
        }
        return next;
    }

    private static void step(JsonNode node, Segment segment, List<JsonNode> into) {
        switch (segment) {
            case Name name -> {
                JsonNode child = node.isObject() ? node.get(name.name()) : null;
                if (child != null) {
                    into.add(child);
                }
            }
            case Index index -> {
                if (node.isArray() && index.index() < node.size()) {
                    into.add(node.get(index.index()));
                }
            }
            case Wildcard wildcard -> {
                if (node.isObject() || node.isArray()) {
                    node.forEach(into::add);
                }
            }
        }
    }

    /** The text of the first scalar node the selector points at, or null. */
    String firstScalar(JsonNode root) {
        for (JsonNode node : resolve(root)) {
            if (node.isValueNode() && !node.isNull()) {
                return JsonNodes.asText(node);
            }
        }
        return null;
    }
}
