package io.floci.aws.services.redshift.proxy;

import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@ResourceLock(ParallelLocks.REDSHIFT_COPY_LIMITS)
class JsonPathsTest {

    private static JsonPaths paths(String... expressions) {
        return JsonPaths.parse(("{\"jsonpaths\": [\"" + String.join("\",\"", expressions) + "\"]}")
                .getBytes(StandardCharsets.UTF_8)).orElseThrow();
    }

    private static String load(JsonPaths paths, int columns, String data) throws IOException {
        List<String> names = IntStream.range(0, columns).mapToObj(i -> "c" + i).toList();
        ByteArrayOutputStream csv = new ByteArrayOutputStream();
        JsonLinesToCsvConverter.convert(new ByteArrayInputStream(data.getBytes(StandardCharsets.UTF_8)),
                new JsonMapping(names, false, paths), csv);
        return csv.toString(StandardCharsets.UTF_8);
    }

    @Test
    void readsNestedValuesInBothNotations() throws IOException {
        String data = "{\"id\": 1, \"user\": {\"first name\": \"Ana\", \"tags\": [\"x\", {\"k\": \"y\"}]}}\n";
        assertEquals("1,Ana,y\n", load(paths("$.id", "$.user.first name", "$.user.tags[1].k"), 3, data));
        assertEquals("1,Ana,y\n", load(paths("$['id']", "$['user']['first name']", "$['user']['tags'][1]['k']"), 3, data));
    }

    @Test
    void theRootPathReadsTheWholeRecordInBothNotations() throws IOException {
        String data = "{\"id\": 1, \"tags\": [\"a\", null]}\n";
        String row = "1,\"{\"\"id\"\":1,\"\"tags\"\":[\"\"a\"\",null]}\"\n";
        assertEquals(row, load(paths("$.id", "$"), 2, data));
        assertEquals(row, load(paths("$['id']", "$"), 2, data));
        assertEquals("\"[1,{\"\"k\"\":2}]\",1\n", load(paths("$", "$[0]"), 2, "[1, {\"k\": 2}]"));
    }

    @Test
    void readsRecordsThatAreArrays() throws IOException {
        assertEquals("MLB,1\nNHL,2\n", load(paths("$[2]", "$[0]"), 2, "[1,\"Sports\",\"MLB\"]\n[2,\"Sports\",\"NHL\"]"));
    }

    @Test
    void aMissingObjectMemberIsNull() throws IOException {
        assertEquals("1,,\n", load(paths("$.id", "$.name", "$.address.city"), 3, "{\"id\": 1}"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"tags\": [\"a\"]}", "{\"tags\": \"a\"}", "{\"tags\": null}", "{}"})
    void aMissingArrayElementFailsTheRecord(String data) {
        S3CopySimulator.S3TransferException error = assertThrows(S3CopySimulator.S3TransferException.class,
                () -> load(paths("$.tags[1]"), 1, data));
        assertEquals("22P04", error.sqlState());
        assertEquals("Invalid JSONPath format: Not an array or index out of range", error.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"id", "$id", "$.", "$..id", "$.*", "$.tags[*]", "$.tags[-1]", "$.tags[?(@.a)]",
            "$['a'].b", "$.a['b']", "$['a'", "$['']", "$.owner'sName"})
    void refusesAPathThatDoesNotNameOneElementInOneNotation(String path) {
        S3CopySimulator.S3TransferException error = assertThrows(S3CopySimulator.S3TransferException.class,
                () -> paths(path));
        assertTrue(error.getMessage().endsWith(": " + path), error.getMessage());
    }

    @Test
    void refusesAFileThatMixesTheNotations() throws IOException {
        for (String[] mixed : new String[][]{{"$.id", "$[0]", "$['name']"}, {"$['name']", "$.id"}}) {
            S3CopySimulator.S3TransferException error = assertThrows(S3CopySimulator.S3TransferException.class,
                    () -> paths(mixed));
            assertTrue(error.getMessage().endsWith(": " + mixed[mixed.length - 1]), error.getMessage());
        }
        assertEquals("a,b\n", load(paths("$[0]", "$[1]['k']"), 2, "[\"a\", {\"k\": \"b\"}]"));
    }

    @Test
    void refusesARowThatRepeatsALargeValuePastTheSizeLimit() throws IOException {
        long limit = S3CopySimulator.COPY_TRANSFORM_MAX_OBJECT_BYTES;
        S3CopySimulator.COPY_TRANSFORM_MAX_OBJECT_BYTES = 25;
        try {
            String data = "{\"a\": \"0123456789\"}";
            assertEquals("0123456789,0123456789\n", load(paths("$.a", "$.a"), 2, data));
            assertEquals("54000", assertThrows(S3CopySimulator.S3TransferException.class,
                    () -> load(paths("$.a", "$.a", "$.a"), 3, data)).sqlState());
            assertEquals("\u00e9".repeat(12) + "\n", load(paths("$.a"), 1, "{\"a\": \"" + "\u00e9".repeat(12) + "\"}"));
            assertEquals("54000", assertThrows(S3CopySimulator.S3TransferException.class,
                    () -> load(paths("$.a"), 1, "{\"a\": \"" + "\u00e9".repeat(12) + "x\"}")).sqlState());
        } finally {
            S3CopySimulator.COPY_TRANSFORM_MAX_OBJECT_BYTES = limit;
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "{\"jsonpaths\": [\"$.a\"]", "[\"$.a\"]", "{\"jsonpaths\": [\"$.a\"]} {}",
            "{\"jsonpaths\": [\"$.a\"]} x", "{\"jsonpaths\": [\"\"]}", "{\"jsonpaths\": [1]}", "{\"jsonpaths\": \"$.a\"}"})
    void refusesAFileThatIsNotOneObjectOfPaths(String file) {
        assertEquals("XX000", assertThrows(S3CopySimulator.S3TransferException.class,
                () -> JsonPaths.parse(file.getBytes(StandardCharsets.UTF_8))).sqlState());
    }

    @Test
    void aFileWithAnotherKeyIsIgnored() {
        assertTrue(JsonPaths.parse("{\"paths\": [\"$.a\"]}".getBytes(StandardCharsets.UTF_8)).isEmpty());
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 3})
    void refusesAnotherNumberOfPathsThanColumns(int columns) {
        S3CopySimulator.S3TransferException error = assertThrows(S3CopySimulator.S3TransferException.class,
                () -> load(paths("$.a", "$.b"), columns, "{}"));
        assertEquals("Number of jsonpaths and the number of columns should match. JSONPath size: 2, "
                + "Number of columns in table or column list: " + columns, error.getMessage());
    }
}
