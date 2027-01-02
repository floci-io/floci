package io.floci.aws.services.dynamodb.v2;

import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/** An item in a file. It is read when somebody asks for more than a key or the size, and only once. */
final class DynamoDbFiledItem implements DynamoDbItemBytes {

    /**
     * The rows of a page. A query finds all its rows by their keys, and only then does somebody ask for the first item.
     * So all places are known, and rows that lie close together in a file are one read.
     */
    static final class Together {

        // A disk reads this much in less time than it takes to go to another place.
        private static final int LARGEST_GAP = 32 * 1024;
        private static final int LARGEST_READ = 1024 * 1024;
        // A sweep walks over all keys of a table and reads no item. It must not keep them all.
        private static final int MOST_ROWS = 1_000;
        private static final Comparator<DynamoDbFiledItem> BY_PLACE = Comparator.comparingLong(row -> row.place.packed());

        private Batch batch = new Batch();

        synchronized DynamoDbFiledItem row(DynamoDbItemBlocks.Item keys, DynamoDbItemFile file,
                                           DynamoDbItemFiles.Place place) {
            if (batch.isFull()) {
                batch = new Batch();
            }
            DynamoDbFiledItem row = new DynamoDbFiledItem(keys, file, place, batch);
            batch.add(row);
            return row;
        }
    }

    /** Rows that are read when somebody asks for one of them. Only its rows keep it. */
    private static final class Batch {

        private List<DynamoDbFiledItem> rows = new ArrayList<>();

        private synchronized boolean isFull() {
            return rows.size() == Together.MOST_ROWS;
        }

        private synchronized void add(DynamoDbFiledItem row) {
            rows.add(row);
        }

        private synchronized void read(DynamoDbFiledItem wanted) {
            if (wanted.json != null) {
                return;
            }
            List<DynamoDbFiledItem> sorted = rows.stream().sorted(Together.BY_PLACE).toList();
            int from = 0;
            for (int to = 1; to <= sorted.size(); to++) {
                if (to == sorted.size() || !isClose(sorted.get(from), sorted.get(to - 1), sorted.get(to))) {
                    read(sorted.subList(from, to));
                    from = to;
                }
            }
            // Those that come later are another read.
            rows = new ArrayList<>();
        }

        private static boolean isClose(DynamoDbFiledItem first, DynamoDbFiledItem last, DynamoDbFiledItem next) {
            return next.place.file() == last.place.file()
                    && next.place.offset() - end(last) <= Together.LARGEST_GAP
                    && end(next) - first.place.offset() <= Together.LARGEST_READ;
        }

        private static int end(DynamoDbFiledItem row) {
            return row.place.offset() + row.place.length();
        }

        private static void read(List<DynamoDbFiledItem> close) {
            int start = close.getFirst().place.offset();
            byte[] bytes = close.getFirst().file.read(start, end(close.getLast()) - start);
            for (DynamoDbFiledItem row : close) {
                row.json = new DynamoDbStoredJson(bytes, row.place.offset() - start, row.place.length());
            }
        }
    }

    private final DynamoDbItemBlocks.Item keys;
    private final DynamoDbItemFile file;
    private final DynamoDbItemFiles.Place place;
    private final Batch batch;
    private volatile DynamoDbStoredJson json;

    /** @param batch the rows it is read with, or null */
    DynamoDbFiledItem(DynamoDbItemBlocks.Item keys, DynamoDbItemFile file, DynamoDbItemFiles.Place place,
                      Batch batch) {
        this.keys = keys;
        this.file = file;
        this.place = place;
        this.batch = batch;
    }

    @Override
    public int size() {
        return keys.size();
    }

    @Override
    public boolean isEmpty() {
        return place.length() == "{}".length();
    }

    @Override
    public boolean knowsKey(String name) {
        return keys.knowsKey(name);
    }

    @Override
    public JsonNode key(String name) {
        return keys.key(name);
    }

    @Override
    public DynamoDbStoredJson json() {
        if (json == null) {
            if (batch != null) {
                batch.read(this);
            } else {
                json = new DynamoDbStoredJson(file.read(place.offset(), place.length()), 0, place.length());
            }
        }
        return json;
    }

    @Override
    public DynamoDbItemBytes apart() {
        DynamoDbStoredJson read = json();
        byte[] own = Arrays.copyOfRange(read.block(), read.offset(), read.offset() + read.length());
        return DynamoDbItemBlocks.apart(new DynamoDbItemFormat.Encoded(own, own.length, size()));
    }

    @Override
    public int heldBytes() {
        DynamoDbStoredJson read = json;
        return keys.heldBytes() + (read == null ? 0 : read.block().length);
    }
}
