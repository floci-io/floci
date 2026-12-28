package io.floci.aws.services.athena;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class AthenaPreparedSqlTest {

    @Test
    void prepareKeepsTheStatementAsWritten() {
        assertEquals(new AthenaPreparedSql.Prepare("by_year", "SELECT *\nFROM nation -- all\nWHERE year = ?"),
                AthenaPreparedSql.parse("-- lead\nprepare by_year from\n "
                        + "SELECT *\nFROM nation -- all\nWHERE year = ?"));
    }

    @Test
    void executeReadsItsValuesAtTheTopLevelCommas() {
        assertEquals(new AthenaPreparedSql.Execute("by_year", List.of()),
                AthenaPreparedSql.parse("Execute by_year"));
        assertEquals(new AthenaPreparedSql.Execute("by_year", List.of("2012", " 'a, b -- c'", " ROW(1, 2)")),
                AthenaPreparedSql.parse("EXECUTE by_year /* run */ USING 2012, 'a, b -- c', ROW(1, 2) -- done"));
    }

    @Test
    void deallocateNamesTheStatement() {
        assertEquals(new AthenaPreparedSql.Deallocate("by_year"),
                AthenaPreparedSql.parse("DEALLOCATE\nPREPARE by_year"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"SELECT 'EXECUTE by_year'", "EXECUTE", "EXECUTE x", "EXECUTE by_year 1", "PREPARE by_year",
            "PREPARE by-year FROM SELECT 1", "DEALLOCATE by_year", "EXECUTED by_year"})
    void anythingElseRunsAsWritten(String query) {
        assertEquals(new AthenaPreparedSql.Other(), AthenaPreparedSql.parse(query));
    }
}
