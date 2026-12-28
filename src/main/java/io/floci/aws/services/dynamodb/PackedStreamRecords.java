package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.Gzip;
import io.floci.aws.services.dynamodb.model.DynamoDbStreamRecord;
import tools.jackson.databind.MappingIterator;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;
import java.util.zip.GZIPInputStream;

/**
 * The records of a shard nothing is written to any more, as compressed JSON. They are packed in blocks, so a reader
 * that takes a page unpacks the blocks the page is in and not the whole shard. Nothing unpacked is kept.
 */
final class PackedStreamRecords implements OrderedRecords<DynamoDbStreamRecord> {

    /** The JSON a block takes before the next one starts. Larger ones hardly pack better: deflate looks back 32 KiB. */
    static final int BLOCK_BYTES = 64 * 1024;

    /** Records {@code start} up to {@code end}, counted from the first record packed. */
    private record Block(int start, int end, byte[] packed) {}

    private final ObjectMapper mapper;
    private final List<Block> blocks = new ArrayList<>();
    /** How many of the records packed have been removed since. The first block can still hold some of them. */
    private int removed;
    private final int end;

    PackedStreamRecords(OrderedRecords<DynamoDbStreamRecord> records, ObjectMapper mapper) {
        this.mapper = mapper;
        this.end = records.size();
        ByteArrayOutputStream json = new ByteArrayOutputStream();
        int start = 0;
        for (int i = 0; i < end; i++) {
            json.writeBytes(mapper.writeValueAsBytes(records.get(i)));
            if (json.size() >= BLOCK_BYTES || i == end - 1) {
                byte[] packed = Gzip.compress(json.toByteArray());
                blocks.add(new Block(start, i + 1, packed));
                start = i + 1;
                json.reset();
            }
        }
    }

    /** The blocks still held. Package-private for testing. */
    int blockCount() {
        return blocks.size();
    }

    @Override
    public int size() {
        return end - removed;
    }

    @Override
    public DynamoDbStreamRecord get(int index) {
        return slice(index, index + 1).getFirst();
    }

    @Override
    public List<DynamoDbStreamRecord> slice(int from, int to) {
        if (from < 0 || from > to || to > size()) {
            throw new IndexOutOfBoundsException("Records " + from + " to " + to + " out of bounds for size " + size());
        }
        int first = removed + from;
        int last = removed + to;
        List<DynamoDbStreamRecord> slice = new ArrayList<>(to - from);
        for (Block block : blocks) {
            if (block.end() > first && block.start() < last) {
                slice.addAll(unpack(block).subList(Math.max(first, block.start()) - block.start(),
                        Math.min(last, block.end()) - block.start()));
            }
        }
        return slice;
    }

    /** Finds the block by its newest record, then the record in it. */
    @Override
    public int firstIndexWhere(Predicate<? super DynamoDbStreamRecord> reached) {
        int low = 0;
        int high = blocks.size();
        List<DynamoDbStreamRecord> found = null;
        while (low < high) {
            int middle = (low + high) >>> 1;
            List<DynamoDbStreamRecord> records = unpack(blocks.get(middle));
            if (reached.test(records.getLast())) {
                high = middle;
                found = records;
            } else {
                low = middle + 1;
            }
        }
        if (found == null) {
            return size();
        }
        int index = blocks.get(low).start();
        for (DynamoDbStreamRecord record : found) {
            if (index >= removed && reached.test(record)) {
                break;
            }
            index++;
        }
        return index - removed;
    }

    @Override
    public int leadingWhere(Predicate<? super DynamoDbStreamRecord> accepted) {
        for (Block block : blocks) {
            int index = block.start();
            for (DynamoDbStreamRecord record : unpack(block)) {
                if (index >= removed && !accepted.test(record)) {
                    return index - removed;
                }
                index++;
            }
        }
        return size();
    }

    @Override
    public void removeFirst(int count) {
        if (count < 0 || count > size()) {
            throw new IndexOutOfBoundsException("Cannot remove " + count + " records of " + size());
        }
        removed += count;
        while (!blocks.isEmpty() && blocks.getFirst().end() <= removed) {
            blocks.removeFirst();
        }
    }

    private List<DynamoDbStreamRecord> unpack(Block block) {
        try (InputStream json = new GZIPInputStream(new ByteArrayInputStream(block.packed()));
             MappingIterator<DynamoDbStreamRecord> records =
                     mapper.readerFor(DynamoDbStreamRecord.class).readValues(json)) {
            return records.readAll();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
