package io.floci.aws.services.dynamodb.v2;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.util.List;

/**
 * The items are in files. A record has the key attributes of its item, the size DynamoDB counts for all of it, and its
 * place in the files. So a search, a count and a read of only keys need no file. The rows of a page are read together
 * ({@link DynamoDbFiledItem.Together}).
 */
final class DynamoDbFileHome implements DynamoDbItemHome {

    private static final VarHandle LONG = MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);

    private final class FileArrival implements Arrival {

        private final List<String> keyNames;
        private final DynamoDbItemFormat.Encoded record;
        private final DynamoDbItemFormat.Encoded item;

        private FileArrival(JsonNode item, List<String> keyNames) {
            this.keyNames = keyNames;
            this.item = DynamoDbItemFormat.encode(item, List.of());
            this.record = DynamoDbFileHome.record(item, keyNames, this.item.size());
        }

        @Override
        public DynamoDbItemFormat.Encoded record() {
            return record;
        }

        @Override
        public void save(byte[] key, byte[][] slots) {
            slots[0] = slot(files.add(key, item, record, keyNames));
        }
    }

    /** Reads the items of the files there were at one time. */
    private record FileReader(DynamoDbItemFile[] files, DynamoDbFiledItem.Together rows) implements Reader {

        @Override
        public DynamoDbItemBytes read(DynamoDbItemBlocks.Block[] blocks, long position) {
            DynamoDbItemFiles.Place place = place(blocks, position);
            DynamoDbItemBlocks.Item keys = DynamoDbItemBlocks.item(blocks, position);
            return rows == null ? new DynamoDbFiledItem(keys, files[place.file()], place, null)
                    : rows.row(keys, files[place.file()], place);
        }

        @Override
        public Reader ofPage() {
            return new FileReader(files, new DynamoDbFiledItem.Together());
        }
    }

    private final DynamoDbItemFiles files;

    DynamoDbFileHome(DynamoDbItemFiles files) {
        this.files = files;
    }

    private static byte[] slot(DynamoDbItemFiles.Place place) {
        byte[] slot = new byte[Long.BYTES];
        LONG.set(slot, 0, place.packed());
        return slot;
    }

    private static DynamoDbItemFiles.Place place(byte[] slot) {
        return DynamoDbItemFiles.Place.of((long) LONG.get(slot, 0));
    }

    private static DynamoDbItemFiles.Place place(DynamoDbItemBlocks.Block[] blocks, long position) {
        return place(DynamoDbItemBlocks.key(blocks, position, 1));
    }

    @Override
    public int slots() {
        return 1;
    }

    @Override
    public Arrival arrival(JsonNode item, List<String> keyNames) {
        return new FileArrival(item, keyNames);
    }

    @Override
    public DynamoDbItemFormat.Encoded record(JsonNode item, List<String> keyNames) {
        return record(item, keyNames, ((DynamoDbStoredItem) item).storedSize());
    }

    private static DynamoDbItemFormat.Encoded record(JsonNode item, List<String> keyNames, int size) {
        ObjectNode keys = JsonNodeFactory.instance.objectNode();
        for (String name : keyNames) {
            JsonNode value = item.get(name);
            if (value != null) {
                keys.set(name, value);
            }
        }
        DynamoDbItemFormat.Encoded encoded = DynamoDbItemFormat.encode(keys, keyNames);
        return new DynamoDbItemFormat.Encoded(encoded.bytes(), encoded.length(), size);
    }

    @Override
    public Reader reader() {
        return new FileReader(files.all(), null);
    }

    @Override
    public void leave(DynamoDbItemBlocks.Block[] blocks, long position) {
        files.leave(place(blocks, position), DynamoDbItemBlocks.key(blocks, position, 0).length);
    }

    @Override
    public void vacuum(Living living, List<String> keyNames) {
        files.vacuum(new DynamoDbItemFiles.Living() {
            @Override
            public DynamoDbItemFormat.Encoded record(byte[] key) {
                return living.record(key);
            }

            @Override
            public void moved(byte[] key, DynamoDbItemFiles.Place place) {
                living.moved(key, slot(place));
            }
        }, keyNames);
    }

    @Override
    public void load(List<String> keyNames, Found found) {
        files.load(keyNames, item -> record(DynamoDbItemBlocks.apart(item).read(), keyNames, item.size()),
                new DynamoDbItemFiles.Found() {
                    @Override
                    public DynamoDbItemFiles.Place known(byte[] key) {
                        byte[] slot = found.known(key);
                        return slot == null ? null : place(slot);
                    }

                    @Override
                    public void item(byte[] key, DynamoDbItemFormat.Encoded record, DynamoDbItemFiles.Place place) {
                        found.item(key, record, slot(place));
                    }
                });
    }

    @Override
    public void drop() {
        files.drop();
    }
}
