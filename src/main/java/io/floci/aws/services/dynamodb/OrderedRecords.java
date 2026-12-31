package io.floci.aws.services.dynamodb;

import java.util.List;
import java.util.function.Predicate;

/** What a stream shard holds, oldest first: read by position, and trimmed from the head. Not thread-safe. */
interface OrderedRecords<T> {

    int size();

    default boolean isEmpty() {
        return size() == 0;
    }

    /** The element {@code index} places after the oldest. */
    T get(int index);

    default T getFirst() {
        return get(0);
    }

    default T getLast() {
        return get(size() - 1);
    }

    /** The elements from position {@code from} up to, and without, {@code to}. */
    List<T> slice(int from, int to);

    /**
     * The position of the first element {@code reached} accepts, or {@link #size()} when it accepts none. The
     * elements must be ordered for it: once one is accepted, every newer one is too.
     */
    int firstIndexWhere(Predicate<? super T> reached);

    /** How many elements at the head {@code accepted} accepts, up to the first it does not. */
    int leadingWhere(Predicate<? super T> accepted);

    /** Removes the {@code count} oldest elements. */
    void removeFirst(int count);
}
