package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class CsvParserTest {

    /**
     * The file from the Step Functions "how Step Functions parses input CSV files" reference,
     * whose third field carries a doubled quote and a line break and whose fourth field is an
     * unquoted object relying on doubled quotes to survive States.StringToJson.
     */
    @Test
    void parsesTheAwsReferenceRecord() {
        String csv = "abc,123,\"This string contains commas, a double quotation marks (\"\"), "
                + "and a newline (\n)\",{\"\"MyKey\"\":\"\"MyValue\"\"},\"[1,2,3]\"";

        List<List<String>> rows = CsvParser.parseAll(csv, ',');

        assertEquals(1, rows.size(), "the quoted newline must not split the record");
        assertEquals(List.of(
                "abc",
                "123",
                "This string contains commas, a double quotation marks (\"), and a newline (\n)",
                "{\"MyKey\":\"MyValue\"}",
                "[1,2,3]"), rows.get(0));
    }

    @Test
    void doubledQuotesSurviveInAnUnquotedField() {
        assertEquals(List.of("{\"MyKey\":\"MyValue\"}"),
                CsvParser.parseAll("{\"\"MyKey\"\":\"\"MyValue\"\"}", ',').get(0));
    }

    @Test
    void doubledQuotesSurviveInAQuotedField() {
        assertEquals(List.of("a\"b"), CsvParser.parseAll("\"a\"\"b\"", ',').get(0));
    }

    /** A field that opens with a quote still follows CSV rules, so "" stays an empty field. */
    @Test
    void aQuotedEmptyFieldStaysEmpty() {
        assertEquals(List.of("", "x"), CsvParser.parseAll("\"\",x", ',').get(0));
    }

    @Test
    void backslashEscapesABackslash() {
        String csv = "path,size\nC:\\\\Program Files\\\\MyApp.exe,6534512\n";

        List<List<String>> rows = CsvParser.parseAll(csv, ',');

        assertEquals(List.of("C:\\Program Files\\MyApp.exe", "6534512"), rows.get(1));
    }

    @Test
    void backslashEscapesAQuoteAndTheDelimiter() {
        assertEquals(List.of("a\"b"), CsvParser.parseAll("a\\\"b", ',').get(0));
        assertEquals(List.of("a,b"), CsvParser.parseAll("a\\,b", ',').get(0));
        assertEquals(List.of("a|b"), CsvParser.parseAll("a\\|b", '|').get(0));
    }

    /** AWS drops a backslash that precedes anything else and keeps the character. */
    @Test
    void backslashBeforeAnyOtherCharacterIsDropped() {
        assertEquals(List.of("azb"), CsvParser.parseAll("a\\zb", ',').get(0));
    }

    @Test
    void honoursANonCommaDelimiter() {
        assertEquals(List.of("a", "b,c"), CsvParser.parseAll("a|\"b,c\"", '|').get(0));
    }

    @Test
    void skipsABlankTrailingLine() {
        assertEquals(1, CsvParser.parseAll("a,b\n", ',').size());
    }

    /**
     * S3 Select expects a backslash to stay put, so the backslash rules above must not reach
     * parseLine.
     */
    @Test
    void parseLineKeepsBackslashesLiteral() {
        assertEquals(List.of("C:\\Users\\x"), CsvParser.parseLine("C:\\Users\\x"));
    }

    @Test
    void parseLineKeepsQuotedCommasTogether() {
        assertEquals(List.of("a", "b,c"), CsvParser.parseLine("a,\"b,c\""));
    }

    @Test
    void parseLineSplitsAtTheDelimiterItIsGiven() {
        assertEquals(List.of("a,b", "c\td", ""), CsvParser.parseLine("a,b\t\"c\td\"\t", "\t"));
        assertEquals(List.of("a:b", "c::d", ""), CsvParser.parseLine("a:b::\"c::d\"::", "::"));
        assertEquals(List.of("a", "b"), CsvParser.parseLine("a\uD83D\uDE00b", "\uD83D\uDE00"));
    }

    @Test
    void parseLineReturnsOneEmptyFieldForAnEmptyLine() {
        assertEquals(List.of(""), CsvParser.parseLine(""));
    }

    @Test
    void parseRecordsWithNullsReadsAnUnquotedEmptyFieldAsNull() {
        assertEquals(List.of(Arrays.asList(null, "", "a", null)), CsvParser.parseRecordsWithNulls(",\"\",a,\n"));
    }

    @Test
    void parseRecordsWithNullsKeepsQuotedFieldsAndInnerQuotes() {
        assertEquals(List.of(List.of("b,c", "x\"y", "")),
                CsvParser.parseRecordsWithNulls("\"b,c\",\"x\"\"y\",\"\"\n"));
    }

    @Test
    void parseRecordsWithNullsKeepsAQuotedLineBreakInItsRecord() {
        assertEquals(List.of(List.of("t", "i"), List.of("a\nb", "1")),
                CsvParser.parseRecordsWithNulls("t,i\n\"a\nb\",1\n"));
    }

    @Test
    void parseRecordsWithNullsSplitsAtACrlfButKeepsOneInsideQuotes() {
        assertEquals(List.of(List.of("t", "i"), List.of("a\r\nb", "1")),
                CsvParser.parseRecordsWithNulls("t,i\r\n\"a\r\nb\",1\r\n"));
    }

    @Test
    void parseRecordsWithNullsKeepsBackslashesLiteral() {
        assertEquals(List.of(List.of("C:\\Users\\x", "a\\\"b")),
                CsvParser.parseRecordsWithNulls("C:\\Users\\x,\"a\\\"\"b\"\n"));
    }

    /** A one column row holding NULL is written as an empty line, and it is still a row. */
    @Test
    void parseRecordsWithNullsReadsAnEmptyLineAsARowHoldingNull() {
        List<String> nullRow = Arrays.asList((String) null);
        assertEquals(List.of(List.of("t"), nullRow, List.of("x"), nullRow),
                CsvParser.parseRecordsWithNulls("t\n\nx\n\n"));
    }

    @Test
    void parseRecordsWithNullsStartsNoRecordAfterTheFinalLineBreak() {
        assertEquals(List.of(List.of("a", "b")), CsvParser.parseRecordsWithNulls("a,b\n"));
        assertEquals(List.of(List.of("a", "b")), CsvParser.parseRecordsWithNulls("a,b"));
    }

    /** Only an empty last line ends the document: spaces or a quoted empty string are still a row. */
    @Test
    void parseRecordsWithNullsKeepsALastLineThatIsNotEmpty() {
        assertEquals(List.of(List.of("t"), List.of(" ")), CsvParser.parseRecordsWithNulls("t\n \n"));
        assertEquals(List.of(List.of("t"), List.of(" ")), CsvParser.parseRecordsWithNulls("t\n "));
        assertEquals(List.of(List.of("t"), List.of("")), CsvParser.parseRecordsWithNulls("t\n\"\"\n"));
        assertEquals(List.of(List.of("t"), List.of("")), CsvParser.parseRecordsWithNulls("t\n\"\""));
    }

    @Test
    void parseRecordsWithNullsReturnsNoRecordForAnEmptyDocument() {
        assertEquals(List.of(), CsvParser.parseRecordsWithNulls(""));
    }
}
