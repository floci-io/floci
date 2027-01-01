package io.floci.aws.services.dynamodb.v2;

import org.jboss.logging.Logger;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.TreeMap;
import java.util.function.Function;

/**
 * The items of one table in a directory, one record behind the other in numbered files. A write appends the new version
 * of an item, and then sets the bit of the old one ({@link DynamoDbItemFile}). A file goes when its last item has left,
 * and a vacuum moves the last items out of the one with the most holes. So the records without their bit are the table,
 * and {@link #load} needs nothing else. When the process ended before it could set the bit, the later version counts.
 *
 * <p>A record is the length of its JSON, the size DynamoDB counts, the length of its key, its number, the JSON, and the
 * key. Records are numbered in the order of the writes, and one that moves keeps its number. A file that is full gets
 * its {@link DynamoDbItemFileKeys}.
 *
 * <p>It relies on the file cache of the operating system and does not call {@code fsync}, on purpose: this is an
 * emulator, not a database server. A write that has returned survives the end of the process, not a power failure. The
 * bit of an old version can reach the disk before the new version does, so then the whole item can be missing.
 */
final class DynamoDbItemFiles {

    /** Where the JSON of an item is. It fits in a long: 24 bits for the file, 16 for the step, and 24 for the length. */
    record Place(int file, int step, int length) {

        private static final int LENGTH_BITS = 24;
        private static final int STEP_BITS = 16;

        static Place of(long packed) {
            return new Place((int) (packed >>> STEP_BITS + LENGTH_BITS),
                    (int) (packed >>> LENGTH_BITS) & (1 << STEP_BITS) - 1, (int) packed & (1 << LENGTH_BITS) - 1);
        }

        long packed() {
            return (long) file << STEP_BITS + LENGTH_BITS | (long) step << LENGTH_BITS | length;
        }

        /** Where its JSON starts in the file. */
        int offset() {
            return step * DynamoDbItemFile.STEP + HEADER;
        }
    }

    /** The table as the vacuum needs it. */
    interface Living {

        /** What the memory holds of the item with this key. */
        DynamoDbItemFormat.Encoded record(byte[] key);

        void moved(byte[] key, Place place);
    }

    /** Learns of the items that are there. A later one with the same key replaces the one before. */
    interface Found {

        /** Where the item with this key is that it already knows, or null. */
        Place known(byte[] key);

        void item(byte[] key, DynamoDbItemFormat.Encoded record, Place place);
    }

    /** A record as it is in a file. */
    private record Saved(byte[] file, int at, int length, int size, int keyLength, long number) {

        private int recordLength() {
            return DynamoDbItemFiles.recordLength(length, keyLength);
        }

        private byte[] key() {
            return Arrays.copyOfRange(file, at + HEADER + length, at + HEADER + length + keyLength);
        }

        private DynamoDbItemFormat.Encoded item() {
            int start = at + HEADER;
            return new DynamoDbItemFormat.Encoded(Arrays.copyOfRange(file, start, start + length), length, size);
        }

        private int step() {
            return at / DynamoDbItemFile.STEP;
        }

        /** After a power failure a file can have zeros in the place of what was not written yet. JSON has none. */
        private boolean hasJson() {
            for (int next = at + HEADER; next < at + HEADER + length; next++) {
                if (file[next] == 0) {
                    return false;
                }
            }
            return true;
        }
    }

    /** All bytes of records whose place is a number of 16 bits. */
    static final int USUAL_FILE = DynamoDbItemFile.STEPS * DynamoDbItemFile.STEP - DynamoDbItemFile.FIRST;

    private static final Logger LOG = Logger.getLogger(DynamoDbItemFiles.class);
    private static final String ITEMS = ".items";
    private static final String KEYS = ".keys";
    private static final int HEADER = 3 * Integer.BYTES + Long.BYTES;

    private final Path directory;
    private final int fileBytes;
    private final DynamoDbVacuumPolicy vacuumPolicy;
    private final DynamoDbItemFile.Before beforeRead;
    private final DynamoDbItemFile.Before beforeWrite;
    // With null for those that are gone.
    private DynamoDbItemFile[] files = new DynamoDbItemFile[0];
    private int newest = -1;
    private DynamoDbItemFileKeys newestKeys;
    private long number;
    private long livingBytes;
    private long holeBytes;
    private boolean gone;

    DynamoDbItemFiles(Path directory) {
        // Holes do not fill the heap, so a full heap is no reason to write more.
        this(directory, USUAL_FILE, new DynamoDbVacuumPolicy(USUAL_FILE, () -> false), () -> { }, () -> { });
    }

    /** @param fileBytes how many bytes of records a file gets, if it has more than one */
    DynamoDbItemFiles(Path directory, int fileBytes, DynamoDbVacuumPolicy vacuumPolicy,
                      DynamoDbItemFile.Before beforeRead, DynamoDbItemFile.Before beforeWrite) {
        this.directory = directory;
        this.fileBytes = fileBytes;
        this.vacuumPolicy = vacuumPolicy;
        this.beforeRead = beforeRead;
        this.beforeWrite = beforeWrite;
    }

    /** The files as they are now. The array never changes. */
    DynamoDbItemFile[] all() {
        return files;
    }

    /** Where the next record can start. */
    private static int recordLength(int length, int keyLength) {
        return Math.ceilDiv(HEADER + length + keyLength, DynamoDbItemFile.STEP) * DynamoDbItemFile.STEP;
    }

    /** @param record what the memory holds of the item, with the values of these key attributes */
    Place add(byte[] key, DynamoDbItemFormat.Encoded item, DynamoDbItemFormat.Encoded record, List<String> keyNames) {
        ByteBuffer bytes = buffer(new byte[recordLength(item.length(), key.length)]);
        bytes.putInt(item.length()).putInt(item.size()).putInt(key.length).putLong(number)
                .put(item.bytes(), 0, item.length()).put(key).rewind();
        Place place = append(bytes, number, key, item.length(), record, keyNames);
        number++;
        return place;
    }

    private static ByteBuffer buffer(byte[] bytes) {
        return ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
    }

    private Place append(ByteBuffer bytes, long recordNumber, byte[] key, int length,
                         DynamoDbItemFormat.Encoded record, List<String> keyNames) {
        int recordLength = bytes.remaining();
        try {
            if (newest < 0 || DynamoDbItemFile.FIRST < files[newest].end()
                    && DynamoDbItemFile.FIRST + fileBytes < files[newest].end() + recordLength) {
                nextFile(keyNames);
            }
            DynamoDbItemFile file = files[newest];
            int step = file.end() / DynamoDbItemFile.STEP;
            file.append(bytes);
            livingBytes += recordLength;
            if (newestKeys != null && !newestKeys.keyNames().equals(keyNames)) {
                // The table got other key attributes in between. A start reads the items of this file.
                newestKeys = null;
            }
            if (newestKeys != null) {
                newestKeys.add(new DynamoDbItemFileKeys.Entry(step, recordNumber, key, length, record));
            }
            return new Place(newest, step, length);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to save an item in " + directory, e);
        }
    }

    private void nextFile(List<String> keyNames) throws IOException {
        if (gone) {
            throw new NoSuchFileException(directory.toString(), null, "the table is deleted");
        }
        Files.createDirectories(directory);
        int full = newest;
        DynamoDbItemFileKeys fullKeys = newestKeys;
        int next = files.length;
        DynamoDbItemFile file = new DynamoDbItemFile(path(next, ITEMS), beforeRead, beforeWrite);
        files = Arrays.copyOf(files, next + 1);
        files[next] = file;
        writeTo(next, new DynamoDbItemFileKeys(keyNames));
        if (0 <= full && files[full].isEmpty()) {
            delete(full);
        } else if (0 <= full && fullKeys != null) {
            save(full, fullKeys);
        }
    }

    /**
     * The next items go to this file. It can have saved keys, for example of a file with its number that a power
     * failure took. They would hide the new items from the next start.
     */
    private void writeTo(int at, DynamoDbItemFileKeys keys) throws IOException {
        Files.deleteIfExists(path(at, KEYS));
        newest = at;
        newestKeys = keys;
    }

    private Path path(int at, String suffix) {
        return directory.resolve(at + suffix);
    }

    private void save(int at, DynamoDbItemFileKeys keys) {
        try {
            keys.save(path(at, KEYS));
        } catch (IOException e) {
            LOG.warnv(e, "Could not save the keys of a file in {0}, the next start takes longer", directory);
        }
    }

    /** The item at this place has a newer version, or is deleted. */
    void leave(Place place, int keyLength) {
        DynamoDbItemFile file = files[place.file()];
        int length = recordLength(place.length(), keyLength);
        file.leave(place.step(), length);
        livingBytes -= length;
        holeBytes += length;
        // The next records go to the newest one, also when it is empty now.
        if (file.isEmpty() && place.file() != newest) {
            delete(place.file());
        }
    }

    /** Readers keep the file in the arrays they have. */
    private void delete(int at) {
        DynamoDbItemFile file = files[at];
        holeBytes -= file.holes();
        files = files.clone();
        files[at] = null;
        try {
            Files.deleteIfExists(path(at, KEYS));
            file.delete();
        } catch (IOException e) {
            LOG.warnv(e, "Could not delete a file without items in {0}", directory);
        }
    }

    /** Moves the items out of the file with the most holes, if there are too many. The next write goes on with it. */
    void vacuum(Living living, List<String> keyNames) {
        if (!vacuumPolicy.tooManyHoles(holeBytes, livingBytes)) {
            return;
        }
        int emptiest = emptiest();
        if (emptiest < 0) {
            return;
        }
        try {
            DynamoDbItemFile file = files[emptiest];
            byte[] bytes = file.read(0, file.end());
            Saved saved;
            for (int at = DynamoDbItemFile.FIRST; (saved = saved(bytes, at)) != null; at += saved.recordLength()) {
                if (!file.hasLeft(saved.step())) {
                    byte[] key = saved.key();
                    living.moved(key, append(buffer(bytes).slice(at, saved.recordLength()), saved.number(), key,
                            saved.length(), living.record(key), keyNames));
                    leave(new Place(emptiest, saved.step(), saved.length()), key.length);
                }
            }
        } catch (UncheckedIOException e) {
            // Every item is still in one of the two files.
            LOG.warnv(e, "Could not move the items out of a file in {0}", directory);
        }
    }

    private int emptiest() {
        int emptiest = -1;
        int most = 0;
        for (int at = 0; at < files.length; at++) {
            if (files[at] != null && at != newest && most < files[at].holes()) {
                emptiest = at;
                most = files[at].holes();
            }
        }
        return emptiest;
    }

    /** The record at this place, or null when there is no whole one. */
    private static Saved saved(byte[] file, int at) {
        if (file.length - at < HEADER) {
            return null;
        }
        ByteBuffer header = buffer(file).position(at);
        Saved saved = new Saved(file, at, header.getInt(), header.getInt(), header.getInt(), header.getLong());
        boolean whole = "{}".length() <= saved.length && 0 <= saved.keyLength
                && (long) at + HEADER + saved.length + saved.keyLength <= file.length
                && at + saved.recordLength() <= file.length;
        return whole ? saved : null;
    }

    /**
     * Opens what an earlier process saved. It is called before any write.
     *
     * @param keyNames the attributes whose values the memory holds
     * @param recordOf what it holds of an item
     */
    void load(List<String> keyNames, Function<DynamoDbItemFormat.Encoded, DynamoDbItemFormat.Encoded> recordOf,
              Found found) {
        try {
            TreeMap<Integer, DynamoDbItemFile> there = openFiles();
            if (there.isEmpty()) {
                return;
            }
            files = new DynamoDbItemFile[there.lastKey() + 1];
            there.forEach((at, file) -> files[at] = file);
            for (int at : there.keySet()) {
                List<DynamoDbItemFileKeys.Entry> entries = DynamoDbItemFileKeys.read(path(at, KEYS), keyNames);
                if (entries != null && hasAll(files[at], entries)) {
                    entries.forEach(entry -> loadRecord(at, entry, found));
                } else {
                    DynamoDbItemFileKeys keys = scan(at, keyNames, recordOf, found);
                    if (at == there.lastKey() && files[at].end() < DynamoDbItemFile.FIRST + fileBytes) {
                        writeTo(at, keys);
                    } else {
                        save(at, keys);
                    }
                }
            }
            for (int at : there.keySet()) {
                holeBytes += files[at].holes();
                if (files[at].isEmpty() && at != newest) {
                    delete(at);
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to open the items in " + directory, e);
        }
    }

    /** After a power failure a file can be shorter than its keys say. */
    private static boolean hasAll(DynamoDbItemFile file, List<DynamoDbItemFileKeys.Entry> entries) {
        if (entries.isEmpty()) {
            return true;
        }
        DynamoDbItemFileKeys.Entry last = entries.getLast();
        return last.step() * DynamoDbItemFile.STEP + recordLength(last.itemLength(), last.key().length) <= file.end();
    }

    /** Reads all records of a file. */
    private DynamoDbItemFileKeys scan(int at, List<String> keyNames,
                                      Function<DynamoDbItemFormat.Encoded, DynamoDbItemFormat.Encoded> recordOf,
                                      Found found) throws IOException {
        DynamoDbItemFile file = files[at];
        byte[] bytes = file.read(0, file.end());
        DynamoDbItemFileKeys keys = new DynamoDbItemFileKeys(keyNames);
        int end = DynamoDbItemFile.FIRST;
        Saved saved;
        while ((saved = saved(bytes, end)) != null) {
            end += saved.recordLength();
            // Also of a record that has left: after a power failure it can be back, and must not win against a new one.
            number = Math.max(number, saved.number() + 1);
            if (file.hasLeft(saved.step())) {
                continue;
            }
            if (!saved.hasJson()) {
                LOG.warnv("An item in {0} is lost, the machine stopped before it was on the disk", directory);
                file.markLeft(saved.step());
                continue;
            }
            DynamoDbItemFileKeys.Entry entry = new DynamoDbItemFileKeys.Entry(saved.step(), saved.number(), saved.key(),
                    saved.length(), recordOf.apply(saved.item()));
            keys.add(entry);
            loadRecord(at, entry, found);
        }
        if (end < file.end()) {
            LOG.warnv("The last {0} bytes of a file in {1} are not a whole item, its write never returned",
                    file.end() - end, directory);
        }
        file.truncate(end);
        return keys;
    }

    private void loadRecord(int at, DynamoDbItemFileKeys.Entry entry, Found found) {
        number = Math.max(number, entry.number() + 1);
        byte[] key = entry.key();
        int length = recordLength(entry.itemLength(), key.length);
        if (files[at].hasLeft(entry.step())) {
            return;
        }
        files[at].count(length);
        livingBytes += length;
        Place place = new Place(at, entry.step(), entry.itemLength());
        Place known = found.known(key);
        if (known != null && entry.number() <= numberAt(known)) {
            leaveLoaded(place, length);
            return;
        }
        found.item(key, entry.record(), place);
        if (known != null) {
            leaveLoaded(known, recordLength(known.length(), key.length));
        }
    }

    /** Files go only when all are loaded. */
    private void leaveLoaded(Place place, int length) {
        files[place.file()].leave(place.step(), length);
        livingBytes -= length;
    }

    private long numberAt(Place place) {
        return buffer(files[place.file()].read(place.offset() - Long.BYTES, Long.BYTES)).getLong();
    }

    private TreeMap<Integer, DynamoDbItemFile> openFiles() throws IOException {
        TreeMap<Integer, DynamoDbItemFile> there = new TreeMap<>();
        if (Files.isDirectory(directory)) {
            try (DirectoryStream<Path> paths = Files.newDirectoryStream(directory, "*" + ITEMS)) {
                for (Path path : paths) {
                    String name = path.getFileName().toString();
                    there.put(Integer.valueOf(name.substring(0, name.length() - ITEMS.length())),
                            new DynamoDbItemFile(path, beforeRead, beforeWrite));
                }
            }
        }
        return there;
    }

    /**
     * Deletes the directory. The open files stay usable, for what was read from them and for a write that comes late.
     * Such a write fails when it needs a new file, which would bring the directory back.
     */
    void drop() {
        gone = true;
        DynamoDbDeletedTables.delete(directory);
    }
}
