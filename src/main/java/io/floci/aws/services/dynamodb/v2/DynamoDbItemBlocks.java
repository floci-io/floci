package io.floci.aws.services.dynamodb.v2;

import tools.jackson.core.JsonParser;
import tools.jackson.databind.JsonNode;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * The items of one table as bytes, one record behind the other in large blocks. A record never changes: a write
 * appends the new version of the item, and the old one becomes a hole that nothing fills. A block goes when its last
 * item has left, and a vacuum moves the last items out. {@link DynamoDbBlockItems} guards every change with its
 * lock. Readers take {@link #all}, an array that never changes either.
 *
 * <p>Only this class and {@link DynamoDbItemFormat} know where the parts of a record are. Everything else asks them.
 *
 * <p>A record is the length of the JSON, the size DynamoDB counts, the JSON with the positions of the key attributes
 * ({@link DynamoDbItemFormat}), and the sortable keys, each behind its length: the one of the table, then one for
 * every index slot, which is empty when the index does not hold the item. The key of the table is also the end of the
 * key of each index row, and is not repeated there.
 */
final class DynamoDbItemBlocks {

    // Small tables stay small, and large blocks are arrays that a collector does not copy.
    // A block and the header of its array fill a power of two: G1 gives a large array whole regions, so a block that
    // is only a header larger than a region would take two of them.
    private static final int ARRAY_HEADER = 32;
    private static final int FIRST_BLOCK = 8 * 1024 - ARRAY_HEADER;
    private static final int LARGEST_BLOCK = 1024 * 1024 - ARRAY_HEADER;
    private static final VarHandle INT = MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.LITTLE_ENDIAN);
    private static final int HEADER = 2 * Integer.BYTES;

    /** Where the bytes of an item are, and the size DynamoDB counts for it. It never changes. */
    record Item(Block block, int offset, int length, int size) {

        JsonNode read() {
            return new DynamoDbStoredItem(this);
        }

        JsonParser parser() {
            return DynamoDbItemFormat.parser(block.bytes, offset, length);
        }

        /** The value of a key attribute, or null when the item does not have it. */
        JsonNode key(String name) {
            return DynamoDbItemFormat.key(block.bytes, offset, length, block.keyNames.indexOf(name));
        }

        /** The item in a block of its own. */
        Item apart() {
            int end = offset + DynamoDbItemFormat.lengthWithKeys(length, block.keyNames.size());
            byte[] bytes = Arrays.copyOfRange(block.bytes, offset, end);
            return new Item(new Block(bytes, block.keyNames, 0), 0, length, size);
        }

        Map<String, Object> parts() {
            return DynamoDbItemFormat.parts(block.bytes, offset, length);
        }

        Map<String, JsonNode> attributes() {
            return DynamoDbItemFormat.attributes(block.bytes, offset, length);
        }

        DynamoDbStoredJson json() {
            return new DynamoDbStoredJson(block.bytes, offset, length);
        }
    }

    /** An item in a block of its own, without key positions. */
    static Item apart(DynamoDbItemFormat.Encoded encoded) {
        return new Item(new Block(encoded.bytes(), List.of(), 0), 0, encoded.length(), encoded.size());
    }

    static final class Block {

        private final byte[] bytes;
        private final List<String> keyNames;
        private final int indexSlots;
        private int end;
        // The bytes of the records that are still in use. Only the writer reads it.
        private int living;

        private Block(byte[] bytes, List<String> keyNames, int indexSlots) {
            this.bytes = bytes;
            this.keyNames = keyNames;
            this.indexSlots = indexSlots;
        }

        /** The attributes whose positions follow the JSON of each item of this block. */
        List<String> keyNames() {
            return keyNames;
        }

        int length() {
            return bytes.length;
        }

        private int intAt(int at) {
            return (int) INT.get(bytes, at);
        }

        /** Where the length of the table's key (0) or of the key of an index slot (from 1) is. */
        private int keyAt(int offset, int key) {
            int at = offset + HEADER + DynamoDbItemFormat.lengthWithKeys(intAt(offset), keyNames.size());
            for (int skipped = 0; skipped < key; skipped++) {
                at += Integer.BYTES + intAt(at);
            }
            return at;
        }
    }

    private List<String> keyNames = List.of();
    private int indexSlots;
    private Block[] blocks = new Block[0];
    private Block newest;
    private int newestAt;
    // Of all blocks: the bytes of the records in use, and those of the records that are not.
    private long livingBytes;
    private long holeBytes;

    /** The blocks as they are now, with null for those that are gone. */
    Block[] all() {
        return blocks;
    }

    /** Starts without blocks. Their records hold the positions of these attributes, and a key for each index slot. */
    void startAgain(List<String> names, int slots) {
        keyNames = names;
        indexSlots = slots;
        blocks = new Block[0];
        newest = null;
        livingBytes = 0;
        holeBytes = 0;
    }

    long livingBytes() {
        return livingBytes;
    }

    long holeBytes() {
        return holeBytes;
    }

    /** The block with the most holes, or -1. The newest one does not count: the next records go there. */
    int emptiest() {
        int emptiest = -1;
        int most = 0;
        for (int at = 0; at < blocks.length; at++) {
            Block block = blocks[at];
            if (block != null && block != newest && most < block.end - block.living) {
                emptiest = at;
                most = block.end - block.living;
            }
        }
        return emptiest;
    }

    /** The bytes of a block that have records. */
    int end(int at) {
        return blocks[at].end;
    }

    static Item item(Block[] blocks, long position) {
        Block block = blocks[DynamoDbSortedPages.block(position)];
        int offset = DynamoDbSortedPages.offset(position);
        return new Item(block, offset + HEADER, block.intAt(offset), block.intAt(offset + Integer.BYTES));
    }

    /** The table's key (0) or the one of an index slot (from 1), or null when the index does not hold the item. */
    static byte[] key(Block[] blocks, long position, int key) {
        Block block = blocks[DynamoDbSortedPages.block(position)];
        int at = block.keyAt(DynamoDbSortedPages.offset(position), key);
        int length = block.intAt(at);
        return 0 < key && length == 0 ? null
                : Arrays.copyOfRange(block.bytes, at + Integer.BYTES, at + Integer.BYTES + length);
    }

    /** Compares a key of the table (0), or the whole key of an index row, which ends with the one of the table. */
    static int compare(byte[] searched, Block[] blocks, long position, int key) {
        Block block = blocks[DynamoDbSortedPages.block(position)];
        int offset = DynamoDbSortedPages.offset(position);
        int compared = 0;
        if (0 < key) {
            int at = block.keyAt(offset, key);
            int length = block.intAt(at);
            compared = Math.min(length, searched.length);
            int order = Arrays.compareUnsigned(searched, 0, compared,
                    block.bytes, at + Integer.BYTES, at + Integer.BYTES + length);
            if (order != 0) {
                return order;
            }
        }
        int at = block.keyAt(offset, 0);
        return Arrays.compareUnsigned(searched, compared, searched.length,
                block.bytes, at + Integer.BYTES, at + Integer.BYTES + block.intAt(at));
    }

    static int recordLength(Block[] blocks, long position) {
        Block block = blocks[DynamoDbSortedPages.block(position)];
        int offset = DynamoDbSortedPages.offset(position);
        return block.keyAt(offset, 1 + block.indexSlots) - offset;
    }

    /** @param indexKeys the key for each index slot, null where the index does not hold the item */
    long add(DynamoDbItemFormat.Encoded item, byte[] tableKey, byte[][] indexKeys) {
        int length = HEADER + item.bytes().length + Integer.BYTES + tableKey.length;
        for (byte[] key : indexKeys) {
            length += Integer.BYTES + (key == null ? 0 : key.length);
        }
        long position = place(length);
        byte[] bytes = blocks[DynamoDbSortedPages.block(position)].bytes;
        int at = DynamoDbSortedPages.offset(position);
        INT.set(bytes, at, item.length());
        INT.set(bytes, at + Integer.BYTES, item.size());
        System.arraycopy(item.bytes(), 0, bytes, at + HEADER, item.bytes().length);
        at = putKey(bytes, at + HEADER + item.bytes().length, tableKey);
        for (byte[] key : indexKeys) {
            at = putKey(bytes, at, key);
        }
        return position;
    }

    private static int putKey(byte[] bytes, int at, byte[] key) {
        int length = key == null ? 0 : key.length;
        INT.set(bytes, at, length);
        if (0 < length) {
            System.arraycopy(key, 0, bytes, at + Integer.BYTES, length);
        }
        return at + Integer.BYTES + length;
    }

    /** Copies a record as it is. */
    long copy(long from) {
        int length = recordLength(blocks, from);
        Block source = blocks[DynamoDbSortedPages.block(from)];
        long position = place(length);
        System.arraycopy(source.bytes, DynamoDbSortedPages.offset(from),
                blocks[DynamoDbSortedPages.block(position)].bytes, DynamoDbSortedPages.offset(position), length);
        return position;
    }

    private long place(int length) {
        if (LARGEST_BLOCK / 4 < length) {
            return take(start(length), length);
        }
        if (newest == null || newest.bytes.length - newest.end < length) {
            // As large as all items together, so a small table does not keep a large block.
            int size = Math.clamp(2 * Long.highestOneBit(livingBytes) - ARRAY_HEADER, FIRST_BLOCK, LARGEST_BLOCK);
            Block full = newest;
            int fullAt = newestAt;
            newestAt = start(Math.max(size, length));
            newest = blocks[newestAt];
            if (full != null && full.living == 0) {
                free(fullAt);
            }
        }
        return take(newestAt, length);
    }

    private int start(int size) {
        int at = 0;
        while (at < blocks.length && blocks[at] != null) {
            at++;
        }
        blocks = Arrays.copyOf(blocks, Math.max(blocks.length, at + 1));
        blocks[at] = new Block(new byte[size], keyNames, indexSlots);
        return at;
    }

    private long take(int at, int length) {
        Block block = blocks[at];
        long position = DynamoDbSortedPages.position(at, block.end);
        block.end += length;
        block.living += length;
        livingBytes += length;
        return position;
    }

    /** Leaves a hole where a record was, and the whole block when it was the last one. */
    void leave(long position) {
        int at = DynamoDbSortedPages.block(position);
        Block block = blocks[at];
        int length = recordLength(blocks, position);
        block.living -= length;
        livingBytes -= length;
        holeBytes += length;
        if (block.living == 0 && (block != newest || livingBytes == 0)) {
            free(at);
        }
    }

    /** Readers keep the block in the arrays they have. */
    private void free(int at) {
        holeBytes -= blocks[at].end;
        if (blocks[at] == newest) {
            newest = null;
        }
        blocks = blocks.clone();
        blocks[at] = null;
    }
}
