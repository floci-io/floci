package io.floci.aws.services.dynamodb.v2;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

class DynamoDbDeletedTablesTest {

    @TempDir
    Path parent;

    private Path table;

    @BeforeEach
    void aTable() throws IOException {
        table = Files.createDirectories(parent.resolve("table"));
        Files.writeString(table.resolve("0.items"), "items");
    }

    private List<String> names() throws IOException {
        try (Stream<Path> paths = Files.list(parent)) {
            return paths.map(path -> path.getFileName().toString()).sorted().toList();
        }
    }

    @Test
    void aDeletedTableLeavesNothing() throws IOException {
        DynamoDbDeletedTables.delete(table);
        assertEquals(List.of(), names());
    }

    @Test
    void aTableWithoutADirectoryNeedsNoMark() throws IOException {
        DynamoDbDeletedTables.delete(parent.resolve("other"));
        assertEquals(List.of("table"), names());
    }

    @Test
    void onlyATableWithAMarkIsDeletedAtTheStart() throws IOException {
        Files.createDirectories(parent.resolve("other"));
        Files.writeString(parent.resolve("table.gone"), "");
        DynamoDbDeletedTables.finish(parent);
        assertEquals(List.of("other"), names());
    }

    @Test
    void aMarkWithoutItsTableGoes() throws IOException {
        Files.writeString(parent.resolve("other.gone"), "");
        DynamoDbDeletedTables.finish(parent);
        assertEquals(List.of("table"), names());
    }
}
