package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class CsvFieldsTest {

    @Test
    void aPlainValueIsLeftAsItIs() {
        assertEquals("a b", CsvFields.escape("a b"));
        assertEquals("", CsvFields.escape(""));
    }

    @Test
    void nullIsAnEmptyField() {
        assertEquals("", CsvFields.escape(null));
    }

    @Test
    void aSeparatorQuoteOrLineBreakIsQuoted() {
        assertEquals("\"a,b\"", CsvFields.escape("a,b"));
        assertEquals("\"a\"\"b\"", CsvFields.escape("a\"b"));
        assertEquals("\"a\nb\"", CsvFields.escape("a\nb"));
        assertEquals("\"a\rb\"", CsvFields.escape("a\rb"));
    }

    @Test
    void onlyTheDelimitersInUseAreQuoted() {
        assertEquals("a,b", CsvFields.escape("a,b", "\t", "\n"));
        assertEquals("\"a\tb\"", CsvFields.escape("a\tb", "\t", "\n"));
        assertEquals("\"a;b\"", CsvFields.escape("a;b", "\t", ";"));
    }

    @Test
    void anEscapedFieldIsParsedBackToItsValue() {
        String value = "a,\"b\",c";

        assertEquals(List.of(value, "d"), CsvParser.parseLine(CsvFields.escape(value) + ",d"));
    }
}
