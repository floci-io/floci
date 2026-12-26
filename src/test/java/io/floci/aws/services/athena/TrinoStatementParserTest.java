package io.floci.aws.services.athena;

import io.floci.aws.services.athena.TrinoStatementParser.NestingLimitException;
import org.antlr.v4.runtime.misc.ParseCancellationException;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class TrinoStatementParserTest {

    private static final int MAX = TrinoStatementParser.MAX_NESTING;

    @Test
    void readsAStatementNestedToTheLimitAndRefusesOneNestedDeeper() {
        for (List<String> level : List.of(List.of("(", ")"), List.of("f(", ")"), List.of("ARRAY[", "]"),
                List.of("CASE WHEN a THEN ", " END"))) {
            String limit = "SELECT " + nested(level, MAX);
            String deeper = "SELECT " + nested(level, MAX + 1);
            // Again, since what the JVM has compiled by then must not change the answer.
            for (int run = 0; run < 3; run++) {
                assertEquals(limit, read(limit));
                assertThrows(NestingLimitException.class, () -> read(deeper));
            }
        }
    }

    @Test
    void refusesWhatNestsTheParserWithoutBrackets() {
        String read = "SELECT " + "- ".repeat(5000) + "a";

        assertEquals(read, read(read));
        assertThrows(NestingLimitException.class, () -> read("SELECT " + "- ".repeat(100_000) + "a"));
        assertThrows(NestingLimitException.class, () -> read("SELECT " + "NOT ".repeat(100_000) + "a"));
    }

    @Test
    void theAngleBracketsOfATypeNestPastTheLimitOfTheOthers() {
        String sql = "SELECT CAST(a AS " + "ARRAY<".repeat(MAX + 1) + "INT" + ">".repeat(MAX + 1) + ")";

        assertEquals(sql, read(sql));
        assertThrows(NestingLimitException.class,
                () -> read("SELECT CAST(a AS " + "ARRAY<".repeat(8000) + "INT" + ">".repeat(8000) + ")"));
    }

    @Test
    void readsAChainOfAnyLength() {
        String chain = "SELECT * FROM t WHERE " + String.join(" OR ", Collections.nCopies(10_000, "(a = 1)"));

        assertEquals(chain, read(chain));
    }

    @Test
    void bracketsInALiteralANameOrACommentDoNotNest() {
        String brackets = "(".repeat(MAX + 1);
        String sql = "SELECT '" + brackets + "', \"" + brackets + "\" /* " + brackets + " */ FROM t";

        assertEquals(sql, read(sql));
    }

    @Test
    void refusesWhatTheGrammarDoesNotRead() {
        for (String sql : List.of("", "SELECT", "SELECT (a", "SELECT a::VARCHAR", "SELECT 1; SELECT 2",
                "SELECT ts AT TIME ZONE zone FROM t")) {
            assertThrows(ParseCancellationException.class, () -> read(sql), sql);
        }
    }

    @Test
    void passesOnAFailureOfTheReader() {
        IllegalArgumentException failure = new IllegalArgumentException("reader");

        assertEquals(failure, assertThrows(IllegalArgumentException.class,
                () -> TrinoStatementParser.read("SELECT 1", tree -> {
                    throw failure;
                })));
    }

    /** The text the tree of {@code sql} covers. */
    private static String read(String sql) {
        return TrinoStatementParser.read(sql, tree -> sql.substring(tree.getStart().getStartIndex(),
                tree.statement().getStop().getStopIndex() + 1));
    }

    private static String nested(List<String> level, int depth) {
        return level.getFirst().repeat(depth) + "a" + level.getLast().repeat(depth);
    }
}
