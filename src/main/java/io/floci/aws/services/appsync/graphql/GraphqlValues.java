package io.floci.aws.services.appsync.graphql;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Unmodifiable copies of GraphQL request values that keep a null, unlike {@code Map.copyOf} and
 * {@code List.copyOf}, which reject one.
 *
 * <p>A null is ordinary GraphQL: {@code getMessages(nextToken: null)} is how a client asks for the first page, a
 * request may send a variable as {@code null}, and an explicit null is not the same as an absent value to a resolver
 * reading {@code ctx.args}.
 */
public final class GraphqlValues {

    private GraphqlValues() {
    }

    /** An unmodifiable copy that keeps null values, or an empty map for {@code null}. */
    public static <V> Map<String, V> copyOf(Map<String, V> values) {
        return values == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(values));
    }

    /** An unmodifiable copy that keeps null elements, or an empty list for {@code null}. */
    public static <V> List<V> copyOf(List<V> values) {
        return values == null ? List.of() : Collections.unmodifiableList(new ArrayList<>(values));
    }
}
