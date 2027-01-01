package io.floci.aws.services.dynamodb.v2;

import io.floci.aws.services.dynamodb.model.GlobalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DynamoDbFileHomeTest {

    private static final DynamoDbVacuumPolicy EAGER = new DynamoDbVacuumPolicy(2_000, () -> true);

    @TempDir
    Path parent;

    private final AtomicInteger reads = new AtomicInteger();

    private Path directory() {
        return parent.resolve("table");
    }

    private DynamoDbBlockItems open(int fileBytes, DynamoDbItemFile.Before beforeRead) {
        return open(fileBytes, beforeRead, () -> { });
    }

    private DynamoDbBlockItems open(int fileBytes, DynamoDbItemFile.Before beforeRead,
                                    DynamoDbItemFile.Before beforeWrite) {
        return open(fileBytes, beforeRead, beforeWrite, table());
    }

    private DynamoDbBlockItems open(int fileBytes, TableDefinition table) {
        return open(fileBytes, () -> { }, () -> { }, table);
    }

    private DynamoDbBlockItems open(int fileBytes, DynamoDbItemFile.Before beforeRead,
                                    DynamoDbItemFile.Before beforeWrite, TableDefinition table) {
        DynamoDbBlockItems items = new DynamoDbBlockItems(EAGER,
                new DynamoDbFileHome(new DynamoDbItemFiles(directory(), fileBytes, EAGER, beforeRead, beforeWrite)));
        items.updateIndexes(table);
        items.load();
        return items;
    }

    private DynamoDbBlockItems open(int fileBytes) {
        return open(fileBytes, reads::incrementAndGet);
    }

    private static TableDefinition table() {
        TableDefinition table = new TableDefinition();
        table.setTableName("t");
        table.setKeySchema(List.of(new KeySchemaElement("id", "HASH")));
        GlobalSecondaryIndex index = new GlobalSecondaryIndex();
        index.setIndexName("byGroup");
        index.setKeySchema(List.of(new KeySchemaElement("group", "HASH")));
        table.setGlobalSecondaryIndexes(new ArrayList<>(List.of(index)));
        return table;
    }

    private static ObjectNode item(String id, int version, int textLength) {
        ObjectNode item = JsonNodeFactory.instance.objectNode();
        item.putObject("id").put("S", id);
        item.putObject("version").put("N", String.valueOf(version));
        if (version % 3 != 0) {
            item.putObject("group").put("S", "g" + version % 5);
        }
        item.putObject("text").put("S", "x".repeat(textLength));
        return item;
    }

    private List<Path> files() throws IOException {
        if (!Files.exists(directory())) {
            return List.of();
        }
        try (Stream<Path> files = Files.list(directory())) {
            return files.sorted().toList();
        }
    }

    @Test
    void anItemIsReadOnceAndOnlyWhenItIsNeeded() {
        DynamoDbBlockItems items = open(4_000);
        for (int i = 0; i < 100; i++) {
            items.put("k" + i, item("k" + i, i, 500));
        }
        assertEquals(100, items.size());
        assertTrue(items.containsKey("k7"));
        JsonNode item = items.get("k7");
        assertEquals("k7", item.get("id").get("S").asString());
        assertEquals("g2", item.get("group").get("S").asString());
        assertEquals(0, reads.get(), "a write, a count, a search or a key has read a file");

        assertEquals("7", item.get("version").get("N").asString());
        assertEquals(item("k7", 7, 500), item);
        assertEquals(1, reads.get(), "one item needs one read");
    }

    /** The sweep for expired items asks every item for this attribute. */
    @Test
    void theExpiryOfAnItemIsInMemory() {
        DynamoDbBlockItems items = open(1_000);
        items.put("k", item("k", 7, 5_000));
        TableDefinition table = table();
        table.setTtlAttributeName("version");
        table.setTtlEnabled(true);
        assertTrue(items.updateIndexes(table));
        reads.set(0);
        items.values().forEach(item -> assertEquals("7", item.get("version").get("N").asString()));
        assertEquals(0, reads.get());
    }

    /** With a restart from time to time. The items, the order of the keys and the indexes are those of a map. */
    @Test
    void randomChangesReadLikeAMapAlsoAfterARestart() {
        for (int fileBytes : new int[] {64, 1_000, 5_000, 60_000}) {
            Random random = new Random(fileBytes);
            Map<String, JsonNode> expected = new TreeMap<>();
            DynamoDbBlockItems items = open(fileBytes);
            for (int step = 0; step < 6_000; step++) {
                String key = "k" + random.nextInt(150);
                if (random.nextInt(4) == 0) {
                    assertEquals(expected.remove(key), items.remove(key));
                } else {
                    ObjectNode item = item(key, step, random.nextInt(random.nextInt(20) == 0 ? 20_000 : 300));
                    assertEquals(expected.put(key, item), items.put(key, item));
                }
                assertEquals(expected.get(key), items.get(key));
                if (random.nextInt(500) == 0) {
                    items = open(fileBytes);
                    assertEquals(expected, new TreeMap<>(items), "after a restart in step " + step);
                }
            }
            assertEquals(expected, new TreeMap<>(items));
            items.drop();
        }
    }

    @Test
    void holesDoNotFillTheDisk() throws IOException {
        DynamoDbBlockItems items = open(10_000);
        for (int step = 0; step < 5_000; step++) {
            items.put("k" + step % 20, item("k" + step % 20, step, 400));
        }
        long bytes = 0;
        for (Path file : files()) {
            bytes += Files.size(file);
        }
        assertTrue(bytes < 60_000, bytes + " bytes for 20 items of 500");
    }

    @Test
    void readersAreRightWhileTheirFilesGo() throws Exception {
        DynamoDbBlockItems items = open(1_000);
        for (int i = 0; i < 50; i++) {
            items.put("k" + i, item("k" + i, 1, 1));
        }
        try (ExecutorService threads = Executors.newFixedThreadPool(4)) {
            List<Future<Integer>> readers = new ArrayList<>();
            for (int reader = 0; reader < 3; reader++) {
                readers.add(threads.submit(() -> {
                    int read = 0;
                    for (int round = 0; round < 200; round++) {
                        for (Map.Entry<String, JsonNode> entry : items.snapshot().entrySet()) {
                            assertEquals(entry.getKey(), entry.getValue().get("id").get("S").asString());
                            int version = Integer.parseInt(entry.getValue().get("version").get("N").asString());
                            assertEquals(item(entry.getKey(), version, version % 200), entry.getValue());
                            read++;
                        }
                    }
                    return read;
                }));
            }
            for (int step = 1; step < 10_000; step++) {
                items.put("k" + step % 50, item("k" + step % 50, step, step % 200));
            }
            for (Future<Integer> reader : readers) {
                assertEquals(200 * 50, reader.get());
            }
        }
    }

    @Test
    void anItemThatIsKeptOutlivesItsTable() throws IOException {
        DynamoDbBlockItems items = open(1_000);
        items.put("k", item("k", 1, 5_000));
        JsonNode kept = items.get("k");
        items.drop();
        assertEquals(List.of(), files());
        assertFalse(Files.exists(directory()));
        assertEquals(item("k", 1, 5_000), kept);
    }

    @Test
    void aWriteReadsNoFile() {
        DynamoDbBlockItems items = open(1_000_000);
        for (int step = 0; step < 300; step++) {
            items.put("k" + step % 10, item("k" + step % 10, step, 400));
        }
        items.remove("k3");
        assertEquals(0, reads.get(), "a write only sets the bit of the old version");
        assertEquals(9, open(1_000_000).size());
    }

    /** The rows of a page are found by their keys, and then read together. */
    @Test
    void neighborsAreOneRead() {
        DynamoDbBlockItems items = open(1_000_000);
        for (int i = 100; i < 300; i++) {
            items.put("k" + i, item("k" + i, i, 400));
        }
        reads.set(0);
        List<JsonNode> page = new ArrayList<>();
        items.snapshot().entrySet().forEach(entry -> page.add(entry.getValue()));
        assertEquals(0, reads.get(), "only the keys are needed so far");
        for (int i = 100; i < 300; i++) {
            assertEquals(item("k" + i, i, 400), page.get(i - 100));
        }
        assertEquals(1, reads.get());
    }

    @Test
    void aStartReadsOnlyTheFileThatIsNotFull() throws IOException {
        DynamoDbBlockItems items = open(10_000);
        Map<String, JsonNode> expected = new TreeMap<>();
        for (int step = 0; step < 200; step++) {
            String key = "k" + step % 90;
            expected.put(key, item(key, step, 400));
            items.put(key, expected.get(key));
        }
        assertTrue(5 < files().size());
        reads.set(0);
        DynamoDbBlockItems again = open(10_000);
        assertEquals(1, reads.get());
        assertEquals(expected, new TreeMap<>(again));
        assertEquals(items.snapshot().keySet(), again.snapshot().keySet());
    }

    /** The keys next to a file are only a shortcut. */
    @Test
    void aStartWithoutTheKeysOfAFileFindsTheSame() throws IOException {
        DynamoDbBlockItems items = open(10_000);
        for (int step = 0; step < 100; step++) {
            items.put("k" + step, item("k" + step, step, 400));
        }
        Map<String, JsonNode> expected = new TreeMap<>(items);
        List<Path> keys = files().stream().filter(file -> file.toString().endsWith(".keys")).toList();
        assertTrue(3 < keys.size());
        Files.delete(keys.get(0));
        byte[] broken = Files.readAllBytes(keys.get(1));
        broken[broken.length / 2] ^= 1;
        Files.write(keys.get(1), broken);
        Files.write(keys.get(2), new byte[5]);
        assertEquals(expected, new TreeMap<>(open(10_000)));
        reads.set(0);
        assertEquals(100, open(10_000).size());
        assertEquals(1, reads.get(), "the keys were not written again");
    }

    /** After a power failure the end of a file can be missing, and its keys are there. */
    @Test
    void itemsThatAreOnlyInTheKeysOfAFileAreLost() throws IOException {
        DynamoDbBlockItems items = open(10_000);
        for (int i = 0; i < 100; i++) {
            items.put("k" + i, item("k" + i, i, 400));
        }
        Path first = files().stream().filter(file -> file.toString().endsWith(".items")).findFirst().orElseThrow();
        assertTrue(Files.exists(Path.of(first.toString().replace(".items", ".keys"))));
        try (SeekableByteChannel channel = Files.newByteChannel(first, StandardOpenOption.WRITE)) {
            channel.truncate(channel.size() - 100);
        }
        for (int start = 0; start < 2; start++) {
            DynamoDbBlockItems reopened = open(10_000);
            assertEquals(99, reopened.size());
            reopened.forEach((key, item) -> assertEquals(items.get(key), item));
        }
    }

    @Test
    void aPlaceIsOneNumber() {
        for (DynamoDbItemFiles.Place place : List.of(new DynamoDbItemFiles.Place(0, 128, 2),
                new DynamoDbItemFiles.Place((1 << 23) - 1, (1 << 16) - 1, (1 << 24) - 1))) {
            assertEquals(place, DynamoDbItemFiles.Place.of(place.packed()));
        }
    }

    /** The process ended between the new version and the bit of the old one. */
    @Test
    void theLaterOfTwoVersionsCounts() throws IOException {
        DynamoDbBlockItems items = open(100_000);
        items.put("k", item("k", 1, 50));
        byte[] first = Files.readAllBytes(files().getFirst());
        items.put("k", item("k", 2, 60));
        try (SeekableByteChannel channel = Files.newByteChannel(files().getFirst(), StandardOpenOption.WRITE)) {
            channel.write(ByteBuffer.wrap(first));
        }

        DynamoDbBlockItems again = open(100_000);
        assertEquals(item("k", 2, 60), again.get("k"));
        again.remove("k");
        assertNull(open(100_000).get("k"), "the older version came back");
    }

    /** The mark of the deleted item is lost in a power failure, after a restart that did not see its number in the table. */
    @Test
    void aNewItemWinsAgainstADeletedOneFromBeforeARestart() throws IOException {
        DynamoDbBlockItems items = open(100_000);
        items.put("k", item("k", 1, 50));
        items.remove("k");
        open(100_000).put("k", item("k", 2, 60));
        try (SeekableByteChannel channel = Files.newByteChannel(files().getFirst(), StandardOpenOption.WRITE)) {
            channel.write(ByteBuffer.allocate(DynamoDbItemFile.FIRST));
        }

        assertEquals(item("k", 2, 60), open(100_000).get("k"));
    }

    /** The process ended in the middle of a write. */
    @Test
    void halfAnItemIsCutOff() throws IOException {
        for (int cut : new int[] {1, 40, 100}) {
            DynamoDbBlockItems items = open(100_000);
            items.put("a", item("a", 1, 50));
            long whole = Files.size(files().getFirst());
            items.put("b", item("b", 2, 60));
            byte[] bytes = Files.readAllBytes(files().getFirst());
            Files.write(files().getFirst(), Arrays.copyOf(bytes, bytes.length - cut));

            DynamoDbBlockItems again = open(100_000);
            assertEquals(Map.of("a", item("a", 1, 50)), new TreeMap<>(again));
            assertEquals(whole, Files.size(files().getFirst()));
            again.put("c", item("c", 4, 10));
            assertEquals(List.of("a", "c"), List.copyOf(new TreeMap<>(open(100_000)).keySet()));
            again.drop();
        }
    }

    /** The end of a file can be lost while the bits at its start, which say what has left, are on the disk. */
    @Test
    void anItemInThePlaceOfALostOneSurvivesARestart() throws IOException {
        DynamoDbBlockItems items = open(100_000);
        items.put("a", item("a", 1, 50));
        long whole = Files.size(files().getFirst());
        items.put("b", item("b", 2, 60));
        long end = Files.size(files().getFirst());
        items.remove("b");
        byte[] bytes = Files.readAllBytes(files().getFirst());
        for (long size : new long[] {whole, end - 40}) {
            Files.write(files().getFirst(), Arrays.copyOf(bytes, (int) size));

            open(100_000).put("c", item("c", 4, 10));

            assertEquals(List.of("a", "c"), List.copyOf(new TreeMap<>(open(100_000)).keySet()));
        }
    }

    /** A start trusts the saved keys of a file, so they must not stay next to one that gets more items. */
    @Test
    void savedKeysDoNotHideItemsThatComeLater() throws IOException {
        DynamoDbBlockItems items = open(10_000);
        items.put("a", item("a", 1, 50));
        items.put("b", item("b", 2, 60));
        items.put("big", item("big", 4, 9_900));
        assertTrue(Files.exists(directory().resolve("0.keys")));
        Files.delete(directory().resolve("1.items"));
        Path first = directory().resolve("0.items");
        Files.write(first, Arrays.copyOf(Files.readAllBytes(first), (int) Files.size(first) - 40));

        DynamoDbBlockItems again = open(10_000);
        again.put("c", item("c", 4, 10));
        again.put("d", item("d", 5, 10));

        assertEquals(List.of("a", "c", "d"), List.copyOf(new TreeMap<>(open(10_000)).keySet()));
    }

    @Test
    void savedKeysOfALostFileDoNotHideTheItemsOfTheNextOne() throws IOException {
        DynamoDbBlockItems items = open(1_500);
        for (int i = 0; i < 4; i++) {
            items.put("k" + i, item("k" + i, i, 900));
        }
        assertTrue(Files.exists(directory().resolve("1.keys")));
        for (int file = 1; file < 4; file++) {
            Files.deleteIfExists(directory().resolve(file + ".items"));
        }

        DynamoDbBlockItems again = open(1_500);
        Set<String> expected = new TreeSet<>(again.keySet());
        for (int i = 4; i < 7; i++) {
            again.put("k" + i, item("k" + i, i, 900));
            expected.add("k" + i);
            assertEquals(expected, new TreeSet<>(open(1_500).keySet()));
        }
    }

    /** A power failure can take items, also old ones. What is there after the next start stays, with all that follows. */
    @Test
    void afterAPowerFailureNothingMoreIsLost() throws IOException {
        for (int seed = 0; seed < 40; seed++) {
            Random random = new Random(seed);
            DynamoDbBlockItems items = open(1_500);
            TreeMap<String, JsonNode> expected = new TreeMap<>();
            for (int start = 0; start < 30; start++) {
                for (int change = random.nextInt(12); change > 0; change--) {
                    String id = "k" + random.nextInt(8);
                    if (random.nextInt(3) == 0) {
                        items.remove(id);
                        expected.remove(id);
                    } else {
                        ObjectNode item = item(id, random.nextInt(100), random.nextInt(300));
                        items.put(id, item);
                        expected.put(id, item);
                    }
                }
                boolean powerFailure = random.nextInt(3) == 0;
                if (powerFailure) {
                    loseTheEnd(random);
                }
                TableDefinition table = table();
                table.setTtlAttributeName("version");
                table.setTtlEnabled(random.nextBoolean());
                items = open(1_500, table);
                if (powerFailure) {
                    expected = new TreeMap<>(items);
                }
                assertEquals(expected, new TreeMap<>(items), "seed " + seed + ", start " + start);
            }
            items.drop();
        }
    }

    /** Of the last file, and sometimes one or two whole files before that. The bits at the start and saved keys stay. */
    private void loseTheEnd(Random random) throws IOException {
        List<Path> files = files().stream().filter(file -> file.toString().endsWith(".items"))
                .sorted(Comparator.comparingInt(file -> Integer.parseInt(file.getFileName().toString().split("\\.")[0])))
                .toList();
        if (files.isEmpty()) {
            return;
        }
        int lost = random.nextInt(Math.min(3, files.size()));
        for (Path file : files.subList(files.size() - lost, files.size())) {
            Files.delete(file);
        }
        Path last = files.get(files.size() - lost - 1);
        byte[] bytes = Files.readAllBytes(last);
        int kept = DynamoDbItemFile.FIRST + random.nextInt(bytes.length - DynamoDbItemFile.FIRST + 1);
        if (random.nextBoolean()) {
            kept = kept / DynamoDbItemFile.STEP * DynamoDbItemFile.STEP;
        }
        Files.write(last, Arrays.copyOf(bytes, kept));
    }

    @Test
    void aFailedReadIsAnErrorAndTheNextOneCanSucceed() {
        AtomicInteger failures = new AtomicInteger(1);
        DynamoDbBlockItems items = open(1_000, () -> {
            if (0 < failures.getAndDecrement()) {
                throw new IOException("the disk is broken");
            }
        });
        items.put("k", item("k", 1, 5_000));
        JsonNode item = items.get("k");
        assertEquals("the disk is broken",
                assertThrows(UncheckedIOException.class, () -> item.get("version")).getCause().getMessage());
        assertEquals("1", item.get("version").get("N").asString());
    }

    @Test
    void aWriteThatCannotBeSavedChangesNothing() throws IOException {
        DynamoDbBlockItems items = open(100);
        items.put("k", item("k", 1, 50));
        // A file in the place of the directory: no new file can be made in it.
        items.drop();
        Files.writeString(directory(), "in the way");
        assertThrows(UncheckedIOException.class, () -> items.put("new", item("new", 1, 50)));
        assertFalse(items.containsKey("new"));
        assertEquals(1, items.size());
    }

    /** As on a full disk: a part of the record is written, and the rest fails. */
    @Test
    void aWriteThatFailsHalfwayLeavesNothingBehind() throws IOException {
        DynamoDbItemFile file = new DynamoDbItemFile(parent.resolve("one"), () -> { }, () -> { });
        file.append(ByteBuffer.wrap(new byte[128]));
        int whole = DynamoDbItemFile.FIRST + 128;
        DynamoDbItemFile full = new DynamoDbItemFile(parent.resolve("one"), () -> { }, () -> {
            Files.write(parent.resolve("one"), new byte[30], StandardOpenOption.APPEND);
            throw new IOException("No space left on device");
        });
        assertThrows(IOException.class, () -> full.append(ByteBuffer.wrap(new byte[64])));
        assertEquals(whole, full.end());
        assertEquals(whole, Files.size(parent.resolve("one")));
    }

    /** An interrupt closes the channel that all threads read. */
    @Test
    void anInterruptedReaderDoesNotStopTheOthers() {
        DynamoDbBlockItems items = open(1_000);
        items.put("k", item("k", 1, 5_000));
        Thread.currentThread().interrupt();
        assertEquals(item("k", 1, 5_000), items.get("k"));
        assertTrue(Thread.interrupted(), "the interrupt is lost");
        assertEquals(item("k", 1, 5_000), items.get("k"));
        items.put("k", item("k", 2, 10));
        assertEquals(item("k", 2, 10), open(1_000).get("k"));
    }

    /** A writer that found the table before DeleteTable removed it. */
    @Test
    void aWriteAfterTheTableIsGoneLeavesNoFile() {
        DynamoDbBlockItems items = open(4_000);
        items.put("a", item("a", 1, 100));
        items.put("b", item("b", 1, 100));
        items.drop();
        assertEquals(item("a", 1, 100), items.put("a", item("a", 2, 100)));
        assertEquals(item("a", 2, 100), items.get("a"));
        assertEquals(item("b", 1, 100), items.remove("b"));
        assertTrue(Files.notExists(directory()));
    }

    /** As above, and the write is the first one of a file. */
    @Test
    void aWriteAfterTheTableIsGoneStartsNoFile() {
        DynamoDbBlockItems items = open(400);
        items.put("a", item("a", 1, 300));
        items.drop();
        assertThrows(UncheckedIOException.class, () -> items.put("b", item("b", 1, 300)));
        assertEquals(item("a", 1, 300), items.get("a"));
        assertTrue(Files.notExists(directory()));
    }

    @Test
    void anIndexThatCannotReadTheItemsChangesNothing() {
        AtomicInteger failures = new AtomicInteger();
        DynamoDbBlockItems items = open(1_000, () -> {
            if (0 < failures.getAndDecrement()) {
                throw new IOException("the disk is broken");
            }
        });
        for (int i = 0; i < 20; i++) {
            items.put("k" + i, item("k" + i, i, 300));
        }
        TableDefinition table = table();
        table.setTtlAttributeName("version");
        table.setTtlEnabled(true);
        failures.set(1);
        assertThrows(UncheckedIOException.class, () -> items.updateIndexes(table));
        for (int i = 0; i < 20; i++) {
            assertEquals(item("k" + i, i, 300), items.get("k" + i));
        }
        items.put("k3", item("k3", 100, 300));
        assertTrue(items.updateIndexes(table));
        assertEquals(item("k3", 100, 300), items.get("k3"));
        assertEquals(20, items.size());
    }

    @Test
    void aLongPageIsAFewReads() {
        DynamoDbBlockItems items = open(1_000_000);
        for (int i = 0; i < 1_500; i++) {
            items.put("k" + i, item("k" + i, i, 100));
        }
        List<JsonNode> page = List.copyOf(items.values());
        reads.set(0);
        page.forEach(item -> assertEquals(100, item.get("text").get("S").asString().length()));
        assertTrue(reads.get() < 10, reads + " reads");
    }

    /** The file has its length and the header of a record, but its item was not on the disk yet. */
    @Test
    void anItemOfZerosIsLostAndTheOthersAreThere() throws IOException {
        DynamoDbBlockItems items = open(60_000);
        for (int i = 0; i < 3; i++) {
            items.put("k" + i, item("k" + i, i, 1_000));
        }
        Path file = files().getFirst();
        byte[] bytes = Files.readAllBytes(file);
        int second = DynamoDbItemFile.FIRST + (bytes.length - DynamoDbItemFile.FIRST) / 3;
        Arrays.fill(bytes, second + 20, second + 900, (byte) 0);
        Files.write(file, bytes);

        DynamoDbBlockItems again = open(60_000);
        assertEquals(2, again.size());
        assertEquals(item("k0", 0, 1_000), again.get("k0"));
        assertEquals(item("k2", 2, 1_000), again.get("k2"));
        again.put("k1", item("k1", 5, 1_000));
        assertEquals(item("k1", 5, 1_000), open(60_000).get("k1"));
    }
}
