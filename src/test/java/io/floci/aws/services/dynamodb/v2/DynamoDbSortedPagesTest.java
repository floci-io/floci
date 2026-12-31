package io.floci.aws.services.dynamodb.v2;

import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.NavigableMap;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DynamoDbSortedPagesTest {

    @Test
    void everyReadIsTheSameAsInASortedMap() {
        for (int seed = 0; seed < 30; seed++) {
            Random random = new Random(seed);
            // Few keys and many, all with the same first bytes or none.
            int keys = new int[] {3, 100, 1_000, 20_000}[seed % 4];
            int partitions = new int[] {1, 7, 1_000_000}[seed % 3];
            Store store = new Store();
            TreeMap<byte[], Long> expected = new TreeMap<>(Arrays::compareUnsigned);
            for (int phase = 0; phase < 4; phase++) {
                int removes = new int[] {10, 50, 90, 30}[phase];
                for (int i = 0; i < 8_000; i++) {
                    byte[] key = key(random.nextInt(keys), partitions);
                    if (random.nextInt(100) < removes) {
                        assertEquals(orNone(expected.remove(key)), store.pages.remove(key, store.blocks));
                    } else {
                        long position = store.add(key);
                        assertEquals(orNone(expected.put(key, position)),
                                store.pages.put(key, position, store.blocks));
                    }
                }
                DynamoDbSortedPages<byte[][]>.Version version = store.pages.version(store.blocks);
                assertEquals(expected.size(), version.size());
                assertRange(expected, version.range(null, null, true), version.range(null, null, false));
                for (int i = 0; i < 300; i++) {
                    byte[] a = bound(random, keys, partitions);
                    byte[] b = bound(random, keys, partitions);
                    assertEquals(orNone(expected.get(a)), version.get(a));
                    byte[] from = Arrays.compareUnsigned(a, b) <= 0 ? a : b;
                    byte[] to = from == a ? b : a;
                    assertRange(expected.subMap(from, true, to, false),
                            version.range(from, to, true), version.range(from, to, false));
                    assertRange(expected.tailMap(from, true),
                            version.range(from, null, true), version.range(from, null, false));
                    assertRange(expected.headMap(to, false),
                            version.range(null, to, true), version.range(null, to, false));
                }
            }
            for (byte[] key : List.copyOf(expected.keySet())) {
                assertEquals(expected.remove(key), store.pages.remove(key, store.blocks));
            }
            assertEquals(0, store.pages.version(store.blocks).size());
            assertRange(expected, store.pages.version(store.blocks).range(null, null, true),
                    store.pages.version(store.blocks).range(null, null, false));
        }
    }

    @Test
    void keysThatArriveInOrderAreKept() {
        Store store = new Store();
        for (int i = 0; i < 100_000; i++) {
            byte[] key = ByteBuffer.allocate(12).putInt(8, i).array();
            store.pages.put(key, store.add(key), store.blocks);
        }
        DynamoDbSortedPages<byte[][]>.Cursor cursor = store.pages.version(store.blocks).range(null, null, true);
        for (int i = 0; i < 100_000; i++) {
            assertEquals(i, ByteBuffer.wrap(Store.key(store.blocks, cursor.next())).getInt(8));
        }
        assertEquals(DynamoDbSortedPages.NONE, cursor.next());
    }

    @Test
    void aReaderSeesOneVersionWhileAWriterGoesOn() throws Exception {
        Store store = new Store();
        for (int i = 0; i < 2_000; i++) {
            byte[] key = key(i, 50);
            store.pages.put(key, store.add(key), store.blocks);
        }
        AtomicReference<DynamoDbSortedPages<byte[][]>.Version> published =
                new AtomicReference<>(store.pages.version(store.blocks));
        AtomicReference<Throwable> failure = new AtomicReference<>();
        List<Thread> readers = new ArrayList<>();
        for (int r = 0; r < 4; r++) {
            readers.add(Thread.ofPlatform().start(() -> {
                try {
                    while (!Thread.currentThread().isInterrupted()) {
                        DynamoDbSortedPages<byte[][]>.Version version = published.get();
                        DynamoDbSortedPages<byte[][]>.Cursor cursor = version.range(null, null, true);
                        byte[] last = null;
                        int count = 0;
                        for (long at = cursor.next(); at != DynamoDbSortedPages.NONE; at = cursor.next()) {
                            byte[] key = Store.key(version.blocks(), at);
                            assertTrue(last == null || Arrays.compareUnsigned(last, key) < 0);
                            last = key;
                            count++;
                        }
                        assertEquals(version.size(), count);
                    }
                } catch (Throwable e) {
                    failure.set(e);
                }
            }));
        }
        Random random = new Random(1);
        for (int i = 0; i < 300_000; i++) {
            byte[] key = key(random.nextInt(4_000), 50);
            if (random.nextBoolean()) {
                store.pages.put(key, store.add(key), store.blocks);
            } else {
                store.pages.remove(key, store.blocks);
            }
            published.set(store.pages.version(store.blocks));
        }
        for (Thread reader : readers) {
            reader.interrupt();
            reader.join();
        }
        assertNull(failure.get());
    }

    private static void assertRange(NavigableMap<byte[], Long> expected, DynamoDbSortedPages<byte[][]>.Cursor forward,
                                    DynamoDbSortedPages<byte[][]>.Cursor backward) {
        for (long position : expected.values()) {
            assertEquals(position, forward.next());
        }
        assertEquals(DynamoDbSortedPages.NONE, forward.next());
        assertEquals(DynamoDbSortedPages.NONE, forward.next());
        for (long position : expected.descendingMap().values()) {
            assertEquals(position, backward.next());
        }
        assertEquals(DynamoDbSortedPages.NONE, backward.next());
    }

    private static long orNone(Long position) {
        return position == null ? DynamoDbSortedPages.NONE : position;
    }

    /** Some keys are the beginning of others, and some are shorter than the first bytes an entry keeps. */
    private static byte[] key(int number, int partitions) {
        long hash = (number % partitions + 1) * 0x9e3779b97f4a7c15L;
        byte[] key = ByteBuffer.allocate(16).putLong(hash).putInt(number / partitions).putInt(0).array();
        return number % 11 == 0 ? Arrays.copyOf(key, 12) : number % 101 == 0 ? Arrays.copyOf(key, 5) : key;
    }

    private static byte[] bound(Random random, int keys, int partitions) {
        byte[] key = key(random.nextInt(keys), partitions);
        return switch (random.nextInt(4)) {
            case 0 -> Arrays.copyOf(key, random.nextInt(key.length + 3));
            case 1 -> new byte[] {(byte) random.nextInt()};
            default -> key;
        };
    }

    /** Keys in blocks of bytes, each behind its length. */
    private static final class Store {

        private static final int BLOCK = 4_096;

        private byte[][] blocks = {new byte[BLOCK]};
        private int end;
        private final DynamoDbSortedPages<byte[][]> pages = new DynamoDbSortedPages<>((key, blocks, position) -> {
            byte[] block = blocks[DynamoDbSortedPages.block(position)];
            int from = DynamoDbSortedPages.offset(position) + 1;
            return Arrays.compareUnsigned(key, 0, key.length, block, from, from + block[from - 1]);
        });

        private long add(byte[] key) {
            if (BLOCK < end + 1 + key.length) {
                blocks = Arrays.copyOf(blocks, blocks.length + 1);
                blocks[blocks.length - 1] = new byte[BLOCK];
                end = 0;
            }
            byte[] block = blocks[blocks.length - 1];
            long position = DynamoDbSortedPages.position(blocks.length - 1, end);
            block[end] = (byte) key.length;
            System.arraycopy(key, 0, block, end + 1, key.length);
            end += 1 + key.length;
            return position;
        }

        private static byte[] key(byte[][] blocks, long position) {
            byte[] block = blocks[DynamoDbSortedPages.block(position)];
            int from = DynamoDbSortedPages.offset(position) + 1;
            return Arrays.copyOfRange(block, from, from + block[from - 1]);
        }
    }
}
