package io.floci.aws.services.dynamodb.v2;

import io.floci.core.storage.StorageFiles;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32C;

/**
 * What a start needs to know of the records of one file, in a small file next to it: the place, the key, and what the
 * memory holds of each item. So a start does not read the items. It is only a shortcut, written once when the file is
 * full. When it is missing, broken or made for other key attributes, the start reads the items instead.
 */
final class DynamoDbItemFileKeys {

    /** What there is to know of one record. */
    record Entry(int step, long number, byte[] key, int itemLength, DynamoDbItemFormat.Encoded record) {
    }

    private static final int FORMAT = 0x44424b31;

    private final List<String> keyNames;
    private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    private final DataOutputStream out = new DataOutputStream(bytes);
    private int count;

    /** @param keyNames the attributes whose values the records have */
    DynamoDbItemFileKeys(List<String> keyNames) {
        this.keyNames = keyNames;
    }

    List<String> keyNames() {
        return keyNames;
    }

    void add(Entry entry) {
        try {
            out.writeInt(entry.step);
            out.writeLong(entry.number);
            out.writeInt(entry.itemLength);
            out.writeInt(entry.record.size());
            out.writeInt(entry.record.length());
            out.writeInt(entry.key.length);
            out.write(entry.key);
            out.writeInt(entry.record.bytes().length);
            out.write(entry.record.bytes());
        } catch (IOException e) {
            throw new IllegalStateException("Memory does not fail like a disk", e);
        }
        count++;
    }

    /** It gets its name when it is complete. */
    void save(Path path) throws IOException {
        ByteArrayOutputStream head = new ByteArrayOutputStream();
        DataOutputStream all = new DataOutputStream(head);
        all.writeInt(keyNames.size());
        for (String name : keyNames) {
            byte[] text = DynamoDbItemKeyBytes.of(name);
            all.writeInt(text.length);
            all.write(text);
        }
        all.writeInt(count);
        bytes.writeTo(all);
        CRC32C sum = new CRC32C();
        sum.update(head.toByteArray());
        ByteArrayOutputStream file = new ByteArrayOutputStream(head.size() + 2 * Long.BYTES);
        DataOutputStream whole = new DataOutputStream(file);
        whole.writeInt(FORMAT);
        whole.writeLong(sum.getValue());
        head.writeTo(whole);
        StorageFiles.writeAtomically(path, unfinished -> Files.write(unfinished, file.toByteArray()));
    }

    /** The entries in the order of their places, or null when it cannot answer for these key attributes. */
    static List<Entry> read(Path path, List<String> keyNames) throws IOException {
        if (!Files.exists(path)) {
            return null;
        }
        byte[] file = Files.readAllBytes(path);
        int head = Integer.BYTES + Long.BYTES;
        if (file.length < head) {
            return null;
        }
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(file));
        int format = in.readInt();
        long expected = in.readLong();
        CRC32C sum = new CRC32C();
        sum.update(file, head, file.length - head);
        if (format != FORMAT || expected != sum.getValue()) {
            return null;
        }
        List<String> names = new ArrayList<>();
        for (int left = in.readInt(); 0 < left; left--) {
            names.add(DynamoDbItemKeyBytes.text(in.readNBytes(in.readInt())));
        }
        if (!names.equals(keyNames)) {
            return null;
        }
        int count = in.readInt();
        List<Entry> entries = new ArrayList<>(count);
        for (int at = 0; at < count; at++) {
            int step = in.readInt();
            long number = in.readLong();
            int itemLength = in.readInt();
            int size = in.readInt();
            int length = in.readInt();
            byte[] key = in.readNBytes(in.readInt());
            byte[] record = in.readNBytes(in.readInt());
            entries.add(new Entry(step, number, key, itemLength, new DynamoDbItemFormat.Encoded(record, length, size)));
        }
        return entries;
    }
}
