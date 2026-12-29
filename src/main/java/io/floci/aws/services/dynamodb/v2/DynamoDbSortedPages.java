package io.floci.aws.services.dynamodb.v2;

import java.util.Arrays;
import java.util.Iterator;
import java.util.NoSuchElementException;
import java.util.function.LongFunction;
import java.util.function.LongUnaryOperator;

/**
 * Positions of keys in blocks of bytes, sorted by the keys: a B+ tree whose pages never change. A write copies the
 * pages on its way to a new root, so a reader of a {@link Version} sees the same entries until it is done, without a
 * lock. Only one thread at a time may write, and it hands the versions to the readers.
 *
 * <p>An entry is two numbers: the first eight bytes of its key, which decide most comparisons, and its position. The
 * rest of the key is read from the blocks. A version holds the blocks too, so the garbage collector keeps those of a
 * late reader.
 *
 * @param <B> the blocks
 */
final class DynamoDbSortedPages<B> {

    static final long NONE = -1;

    private static final int LARGEST_PAGE = 64;

    /** Compares a key with the one that is stored at a position. */
    interface StoredKeys<B> {
        int compare(byte[] key, B blocks, long position);
    }

    /** A page of pages. A page of entries is a plain array: first bytes, position, first bytes, position. */
    private record Inner(Object[] pages, long[] firstBytes) {
    }

    private final StoredKeys<B> storedKeys;
    private Object root = new long[0];
    private int size;
    private Version version;

    // What a write needs on its way down, and its result on the way up. The blocks are let go after it.
    private B blocks;
    private long replaced;
    private Object newSibling;

    DynamoDbSortedPages(StoredKeys<B> storedKeys) {
        this.storedKeys = storedKeys;
    }

    static long position(int block, int offset) {
        return (long) block << 32 | offset;
    }

    static int block(long position) {
        return (int) (position >>> 32);
    }

    static int offset(long position) {
        return (int) position;
    }

    int size() {
        return size;
    }

    /** The entries as they are now, for readers. */
    Version version(B blocks) {
        if (version == null || version.root != root || version.blocks != blocks) {
            version = new Version(root, blocks, size);
        }
        return version;
    }

    long get(byte[] key, B blocks) {
        return get(root, key, blocks);
    }

    private long get(Object root, byte[] key, B blocks) {
        long firstBytes = firstBytes(key);
        Object page = root;
        while (page instanceof Inner inner) {
            page = inner.pages[pageFor(inner, key, firstBytes, blocks)];
        }
        long[] entries = (long[]) page;
        int at = lowerBound(entries, key, firstBytes, blocks);
        return at < entries.length / 2 && compare(key, firstBytes, entries, at, blocks) == 0
                ? entries[2 * at + 1] : NONE;
    }

    /** Adds a key or moves it. @return its position before, or {@link #NONE} */
    long put(byte[] key, long position, B blocks) {
        this.blocks = blocks;
        replaced = NONE;
        Object changed = put(root, key, firstBytes(key), position);
        if (newSibling != null) {
            changed = inner(new Object[] {changed, newSibling});
            newSibling = null;
        }
        root = changed;
        size += replaced == NONE ? 1 : 0;
        this.blocks = null;
        return replaced;
    }

    /** @return the position the key had, or {@link #NONE} */
    long remove(byte[] key, B blocks) {
        this.blocks = blocks;
        replaced = NONE;
        Object changed = remove(root, key, firstBytes(key));
        if (replaced != NONE) {
            while (changed instanceof Inner inner && inner.pages.length == 1) {
                changed = inner.pages[0];
            }
            root = changed == null ? new long[0] : changed;
            size--;
        }
        this.blocks = null;
        return replaced;
    }

    /** Gives every entry a new position, in the order of the keys. */
    void moveAll(LongUnaryOperator newPosition) {
        root = moved(root, newPosition);
    }

    private static Object moved(Object page, LongUnaryOperator newPosition) {
        if (page instanceof Inner inner) {
            Object[] pages = new Object[inner.pages.length];
            for (int at = 0; at < pages.length; at++) {
                pages[at] = moved(inner.pages[at], newPosition);
            }
            return new Inner(pages, inner.firstBytes);
        }
        long[] entries = ((long[]) page).clone();
        for (int at = 1; at < entries.length; at += 2) {
            entries[at] = newPosition.applyAsLong(entries[at]);
        }
        return entries;
    }

    private Object put(Object page, byte[] key, long firstBytes, long position) {
        if (page instanceof long[] entries) {
            int at = lowerBound(entries, key, firstBytes, blocks);
            if (at < entries.length / 2 && compare(key, firstBytes, entries, at, blocks) == 0) {
                long[] copy = entries.clone();
                replaced = copy[2 * at + 1];
                copy[2 * at + 1] = position;
                return copy;
            }
            long[] copy = new long[entries.length + 2];
            System.arraycopy(entries, 0, copy, 0, 2 * at);
            copy[2 * at] = firstBytes;
            copy[2 * at + 1] = position;
            System.arraycopy(entries, 2 * at, copy, 2 * at + 2, entries.length - 2 * at);
            int count = copy.length / 2;
            if (count <= LARGEST_PAGE) {
                return copy;
            }
            int left = splitAt(count, at);
            newSibling = Arrays.copyOfRange(copy, 2 * left, copy.length);
            return Arrays.copyOf(copy, 2 * left);
        }
        Inner inner = (Inner) page;
        int at = pageFor(inner, key, firstBytes, blocks);
        Object changed = put(inner.pages[at], key, firstBytes, position);
        if (newSibling == null) {
            return with(inner, at, changed);
        }
        Object[] pages = new Object[inner.pages.length + 1];
        System.arraycopy(inner.pages, 0, pages, 0, at);
        pages[at] = changed;
        pages[at + 1] = newSibling;
        System.arraycopy(inner.pages, at + 1, pages, at + 2, inner.pages.length - at - 1);
        newSibling = null;
        if (pages.length <= LARGEST_PAGE) {
            return inner(pages);
        }
        int left = splitAt(pages.length, at + 1);
        newSibling = inner(Arrays.copyOfRange(pages, left, pages.length));
        return inner(Arrays.copyOf(pages, left));
    }

    /** In the middle, or before the last one when it was added there: keys that arrive in order fill their pages. */
    private static int splitAt(int count, int added) {
        return added == count - 1 ? count - 1 : count / 2;
    }

    private Object remove(Object page, byte[] key, long firstBytes) {
        if (page instanceof long[] entries) {
            int at = lowerBound(entries, key, firstBytes, blocks);
            if (at == entries.length / 2 || compare(key, firstBytes, entries, at, blocks) != 0) {
                return entries;
            }
            replaced = entries[2 * at + 1];
            if (entries.length == 2) {
                return null;
            }
            long[] copy = new long[entries.length - 2];
            System.arraycopy(entries, 0, copy, 0, 2 * at);
            System.arraycopy(entries, 2 * at + 2, copy, 2 * at, copy.length - 2 * at);
            return copy;
        }
        Inner inner = (Inner) page;
        int at = pageFor(inner, key, firstBytes, blocks);
        Object changed = remove(inner.pages[at], key, firstBytes);
        if (changed == inner.pages[at]) {
            return inner;
        }
        if (changed == null) {
            return inner.pages.length == 1 ? null : without(inner, at);
        }
        return with(inner, at, changed);
    }

    private static Inner with(Inner inner, int at, Object page) {
        Object[] pages = inner.pages.clone();
        pages[at] = page;
        long first = first(page)[0];
        if (first == inner.firstBytes[at]) {
            return new Inner(pages, inner.firstBytes);
        }
        long[] firstBytes = inner.firstBytes.clone();
        firstBytes[at] = first;
        return new Inner(pages, firstBytes);
    }

    private static Inner without(Inner inner, int at) {
        Object[] pages = new Object[inner.pages.length - 1];
        System.arraycopy(inner.pages, 0, pages, 0, at);
        System.arraycopy(inner.pages, at + 1, pages, at, pages.length - at);
        return inner(pages);
    }

    private static Inner inner(Object[] pages) {
        long[] firstBytes = new long[pages.length];
        Arrays.setAll(firstBytes, at -> first(pages[at])[0]);
        return new Inner(pages, firstBytes);
    }

    /** The page of entries that holds the smallest key. */
    private static long[] first(Object page) {
        Object at = page;
        while (at instanceof Inner inner) {
            at = inner.pages[0];
        }
        return (long[]) at;
    }

    private static long firstBytes(byte[] key) {
        long bytes = 0;
        for (int at = 0; at < Long.BYTES; at++) {
            bytes = bytes << 8 | (at < key.length ? key[at] & 0xff : 0);
        }
        return bytes;
    }

    private int compare(byte[] key, long firstBytes, long[] entries, int at, B blocks) {
        int order = Long.compareUnsigned(firstBytes, entries[2 * at]);
        return order != 0 ? order : storedKeys.compare(key, blocks, entries[2 * at + 1]);
    }

    /** The first entry that is not smaller than the key. */
    private int lowerBound(long[] entries, byte[] key, long firstBytes, B blocks) {
        int low = 0;
        int high = entries.length / 2;
        while (low < high) {
            int middle = low + high >>> 1;
            if (compare(key, firstBytes, entries, middle, blocks) > 0) {
                low = middle + 1;
            } else {
                high = middle;
            }
        }
        return low;
    }

    /** The last page that starts with the key or a smaller one, or the first page. */
    private int pageFor(Inner inner, byte[] key, long firstBytes, B blocks) {
        int low = 0;
        int high = inner.pages.length - 1;
        while (low < high) {
            int middle = low + high + 1 >>> 1;
            int order = Long.compareUnsigned(firstBytes, inner.firstBytes[middle]);
            if (order == 0) {
                order = storedKeys.compare(key, blocks, first(inner.pages[middle])[1]);
            }
            if (order < 0) {
                high = middle - 1;
            } else {
                low = middle;
            }
        }
        return low;
    }

    /** The entries as they were when it was taken. */
    final class Version {

        private final Object root;
        private final B blocks;
        private final int size;

        private Version(Object root, B blocks, int size) {
            this.root = root;
            this.blocks = blocks;
            this.size = size;
        }

        B blocks() {
            return blocks;
        }

        int size() {
            return size;
        }

        long get(byte[] key) {
            return DynamoDbSortedPages.this.get(root, key, blocks);
        }

        /**
         * The entries from one key to another, in either direction.
         *
         * @param from the smallest key, which is in the range, or null for no limit
         * @param to the key after the largest one, or null for no limit
         */
        Cursor range(byte[] from, byte[] to, boolean forward) {
            return new Cursor(this, from, to, forward);
        }

        /** What {@code rowAt} makes of each position from one key to another, in the read direction. */
        <T> Iterable<T> rows(byte[] from, byte[] to, boolean forward, LongFunction<T> rowAt) {
            return () -> new Iterator<>() {
                private final Cursor cursor = forward ? range(from, to, true) : range(to, from, false);
                private long next = cursor.next();

                @Override
                public boolean hasNext() {
                    return next != NONE;
                }

                @Override
                public T next() {
                    if (next == NONE) {
                        throw new NoSuchElementException();
                    }
                    T row = rowAt.apply(next);
                    next = cursor.next();
                    return row;
                }
            };
        }
    }

    /** Walks over the entries of one version. */
    final class Cursor {

        private static final int DEEPEST = 12;

        private final Version version;
        private final byte[] end;
        private final long endBytes;
        private final boolean forward;
        private final Inner[] path = new Inner[DEEPEST];
        private final int[] pathAt = new int[DEEPEST];
        private int depth;
        private long[] entries;
        private int at;
        // The first entry of the page that is out of the range, in the read direction.
        private int stop;

        private Cursor(Version version, byte[] from, byte[] to, boolean forward) {
            this.version = version;
            this.forward = forward;
            this.end = forward ? to : from;
            this.endBytes = end == null ? 0 : firstBytes(end);
            byte[] start = forward ? from : to;
            long startBytes = start == null ? 0 : firstBytes(start);
            Object page = version.root;
            while (page instanceof Inner inner) {
                path[depth] = inner;
                pathAt[depth] = start != null ? pageFor(inner, start, startBytes, version.blocks)
                        : forward ? 0 : inner.pages.length - 1;
                page = inner.pages[pathAt[depth++]];
            }
            enter((long[]) page);
            if (start != null) {
                at = lowerBound(entries, start, startBytes, version.blocks) - (forward ? 0 : 1);
            }
        }

        private void enter(long[] page) {
            entries = page;
            int count = page.length / 2;
            if (forward) {
                at = 0;
                stop = end == null || count == 0 || compare(end, endBytes, page, count - 1, version.blocks) > 0
                        ? count : lowerBound(page, end, endBytes, version.blocks);
            } else {
                at = count - 1;
                stop = end == null || count == 0 || compare(end, endBytes, page, 0, version.blocks) <= 0
                        ? -1 : lowerBound(page, end, endBytes, version.blocks) - 1;
            }
        }

        /** The position of the next entry, or {@link #NONE} at the end. */
        long next() {
            while (forward ? stop <= at : at <= stop) {
                if (stop != (forward ? entries.length / 2 : -1) || !nextPage()) {
                    return NONE;
                }
            }
            long position = entries[2 * at + 1];
            at += forward ? 1 : -1;
            return position;
        }

        private boolean nextPage() {
            int level = depth - 1;
            while (0 <= level && pathAt[level] == (forward ? path[level].pages.length - 1 : 0)) {
                level--;
            }
            if (level < 0) {
                return false;
            }
            pathAt[level] += forward ? 1 : -1;
            Object page = path[level].pages[pathAt[level]];
            while (page instanceof Inner inner) {
                path[++level] = inner;
                pathAt[level] = forward ? 0 : inner.pages.length - 1;
                page = inner.pages[pathAt[level]];
            }
            enter((long[]) page);
            return true;
        }
    }
}
