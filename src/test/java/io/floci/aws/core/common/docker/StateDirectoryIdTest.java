package io.floci.aws.core.common.docker;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.testing.StorageFactories;
import io.floci.aws.testutil.LogCapture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StateDirectoryIdTest {

    @TempDir
    Path directory;

    @Test
    void theIdStaysWithTheDirectory() throws IOException {
        Path first = directory.resolve("first");
        String id = id(StateDirectories.start(first));

        assertEquals(id, id(StateDirectories.start(first)));
        assertNotEquals(id, id(StateDirectories.start(directory.resolve("second"))));
        assertEquals(id, id(StateDirectories.start(Files.move(first, directory.resolve("moved")))));
    }

    @ParameterizedTest
    @ValueSource(strings = {"ec2", "ecr", "emr", "emrserverless"})
    void oneServiceThatKeepsItsRecordsThereIsEnoughForAnId(String service) {
        EmulatorConfig config = StorageFactories.config(directory, "000000000000");

        StateDirectories.start(config, Set.of(service));

        assertEquals(id(config), ContainerStorageHelper.defaultLabels(config).get(ContainerStorageHelper.STATE_LABEL));
    }

    @Test
    void aFlociWithItsRecordsInMemoryHasNoIdAndWritesNoFile() {
        StateDirectories.start(directory.resolve("kept"));
        EmulatorConfig config = StorageFactories.config(directory.resolve("kept"), "000000000000");
        EmulatorConfig fresh = StorageFactories.config(directory.resolve("fresh"), "000000000000");

        StateDirectories.start(config, Set.of("s3"));
        StateDirectories.start(fresh, Set.of());

        assertEquals(Optional.empty(), StateDirectoryId.of(config));
        assertFalse(ContainerStorageHelper.defaultLabels(config).containsKey(ContainerStorageHelper.STATE_LABEL));
        assertFalse(Files.exists(directory.resolve("fresh")));
    }

    // Catches: a file cut short by a crash that ends the start, or leaves the directory without an ID for good.
    @ParameterizedTest
    @ValueSource(strings = {"", "{\"id\":\"0123", "{\"id\":\"0123\"}", "[]"})
    void aFileThatHoldsNoIdGetsANewOne(String content) throws IOException {
        Files.writeString(directory.resolve(StateDirectoryId.FILE), content);

        List<String> warnings = LogCapture.warnings(LogCapture.captureFromThisThread(StateDirectoryId.class,
                () -> StateDirectories.start(directory)));

        assertEquals(1, warnings.size(), warnings.toString());
        String id = id(StateDirectories.start(directory));
        assertEquals(32, id.length());
        assertEquals("{\"id\":\"" + id + "\"}", Files.readString(directory.resolve(StateDirectoryId.FILE)));
    }

    @Test
    void aFlociThatCannotWriteTheFileStartsWithoutAnId() throws IOException {
        Path file = Files.createFile(directory.resolve("file"));
        EmulatorConfig config = StorageFactories.config(file, "000000000000");

        List<String> warnings = LogCapture.warnings(LogCapture.captureFromThisThread(StateDirectoryId.class,
                () -> StateDirectories.start(config, Set.of("ec2"))));

        assertEquals(1, warnings.size(), warnings.toString());
        assertEquals(Optional.empty(), StateDirectoryId.of(config));
    }

    // Catches: a start that removes, because it has no record of them, the instances and data of the Floci that had
    // this port before, which that one's data directory still names.
    @Test
    void whatNoRecordNamesIsLeftToTheDirectoryThatCreatedIt() {
        EmulatorConfig first = StateDirectories.start(directory.resolve("first"));
        EmulatorConfig second = StateDirectories.start(directory.resolve("second"));
        EmulatorConfig inMemory = StorageFactories.config(directory.resolve("memory"), "000000000000");
        Map<String, String> created = ContainerStorageHelper.defaultLabels(first);

        assertTrue(StateDirectoryId.keptByAnotherState(second, created));
        assertTrue(StateDirectoryId.keptByAnotherState(inMemory, created));
        assertFalse(StateDirectoryId.keptByAnotherState(first, created));
        assertFalse(StateDirectoryId.keptByAnotherState(first, ContainerStorageHelper.defaultLabels(inMemory)));
        assertFalse(StateDirectoryId.keptByAnotherState(first, null));
    }

    @Test
    void theLogNamesEachOtherDirectoryOnce() {
        Map<String, String> one = ContainerStorageHelper.defaultLabels(StateDirectories.start(directory.resolve("1")));
        Map<String, String> two = ContainerStorageHelper.defaultLabels(StateDirectories.start(directory.resolve("2")));
        EmulatorConfig third = StateDirectories.start(directory.resolve("3"));

        List<String> warnings = LogCapture.warnings(LogCapture.captureFromThisThread(StateDirectoryId.class, () -> {
            assertTrue(StateDirectoryId.keptByAnotherState(third, one));
            assertTrue(StateDirectoryId.keptByAnotherState(third, two));
            assertTrue(StateDirectoryId.keptByAnotherState(third, one));
        }));

        assertEquals(2, warnings.size(), warnings.toString());
        assertTrue(warnings.getFirst().contains("--filter label=" + ContainerStorageHelper.STATE_LABEL + "="
                + one.get(ContainerStorageHelper.STATE_LABEL)), warnings.getFirst());
        assertTrue(warnings.getLast().contains(two.get(ContainerStorageHelper.STATE_LABEL)), warnings.getLast());
    }

    private static String id(EmulatorConfig config) {
        return StateDirectoryId.of(config).orElseThrow();
    }
}
