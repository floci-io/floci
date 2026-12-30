package io.floci.aws.core.common;

import java.util.ArrayList;
import java.util.List;

public class CsvParser {

    private CsvParser() {}

    /**
     * Parses one comma separated line. A field that opens with a quote may hold commas, and a
     * doubled quote inside it stands for a single quote. Backslashes stay literal, which is what
     * S3 Select expects of its input.
     */
    public static List<String> parseLine(String line) {
        return parseLine(line, ",");
    }

    /** As {@link #parseLine(String)}, for a line whose fields {@code delimiter} separates, not commas. */
    public static List<String> parseLine(String line, String delimiter) {
        return scan(line, delimiter, false, false).get(0).fields();
    }

    /**
     * Parses a whole comma separated document, the result file of an Athena query, with the rules
     * of {@link #parseLine}, except that an empty field written without quotes is {@code null}.
     * That is how DuckDB writes a NULL to a CSV, with an empty string written as {@code ""}. A
     * quoted field may also hold line breaks, and an empty line is a record of one NULL, which is
     * how a one column row holding NULL is written. Only the line break that ends the document
     * does not start another record.
     */
    public static List<List<String>> parseRecordsWithNulls(String content) {
        List<Record> records = scan(content, ",", false, true);
        List<String> last = records.getLast().fields();
        if (last.size() == 1 && last.get(0) == null) {
            records.removeLast();
        }
        return records.stream().map(Record::fields).toList();
    }

    /**
     * Parses a whole text delimited document with the rules of {@link #parseLine}: a quoted field may hold line breaks,
     * and backslashes stay literal. A line carrying no fields at all is skipped.
     *
     * @throws IllegalArgumentException when the document ends inside a quoted field
     */
    public static List<List<String>> parseRecords(String content, char delimiter) {
        List<Record> records = scan(content, String.valueOf(delimiter), false, false);
        if (records.getLast().unclosed()) {
            throw new IllegalArgumentException("A quoted field is not closed.");
        }
        return records.stream()
                .filter(record -> !record.blank())
                .map(Record::fields)
                .toList();
    }

    public static List<List<String>> parseAll(String content) {
        return parseAll(content, ',');
    }

    /**
     * Parses a whole text delimited document the way Step Functions reads an ItemReader dataset.
     * On top of the quoting above, a quoted field may hold line breaks, a doubled quote in an
     * unquoted field stands for a single quote, and a backslash escapes another backslash, a
     * quote or the delimiter. A backslash before anything else is dropped, as AWS documents. A
     * line carrying no fields at all is skipped, as a trailing newline is normal.
     */
    public static List<List<String>> parseAll(String content, char delimiter) {
        List<List<String>> rows = new ArrayList<>();
        for (Record record : scan(content, String.valueOf(delimiter), true, false)) {
            if (!record.blank()) {
                rows.add(record.fields());
            }
        }
        return rows;
    }

    /** {@code unclosed} is a last record that ended inside a quoted field. */
    private record Record(List<String> fields, boolean quoted, boolean unclosed) {
        boolean blank() {
            return !quoted && fields.size() == 1 && fields.get(0).isBlank();
        }
    }

    /**
     * The single quote tracking loop behind every entry point, so the escaping rules live in one
     * place. Only a quote opening a field starts a quoted run: a quote further in is literal, which
     * is what lets an unquoted field carry a doubled quote. Always returns at least one record.
     */
    private static List<Record> scan(String content, String delimiter, boolean backslashEscapes,
            boolean unquotedEmptyIsNull) {
        List<Record> records = new ArrayList<>();
        List<String> fields = new ArrayList<>();
        StringBuilder field = new StringBuilder();
        boolean inQuotes = false;
        boolean quoted = false;
        boolean fieldQuoted = false;
        boolean fieldStart = true;

        for (int i = 0; i < content.length(); i++) {
            char c = content.charAt(i);
            char next = i + 1 < content.length() ? content.charAt(i + 1) : '\0';

            if (backslashEscapes && c == '\\' && i + 1 < content.length()) {
                if (next == '\\' || next == '"') {
                    field.append(next);
                    i++;
                } else if (content.startsWith(delimiter, i + 1)) {
                    field.append(delimiter);
                    i += delimiter.length();
                }
                fieldStart = false;
                continue;
            }

            if (c == '"') {
                if (inQuotes) {
                    if (next == '"') {
                        field.append('"');
                        i++;
                    } else {
                        inQuotes = false;
                    }
                } else if (fieldStart) {
                    inQuotes = true;
                    quoted = true;
                    fieldQuoted = true;
                } else {
                    field.append('"');
                    if (next == '"') {
                        i++;
                    }
                }
                fieldStart = false;
                continue;
            }

            if (inQuotes) {
                field.append(c);
                continue;
            }

            if (content.startsWith(delimiter, i)) {
                i += delimiter.length() - 1;
                fields.add(fieldValue(field, fieldQuoted, unquotedEmptyIsNull));
                field.setLength(0);
                fieldQuoted = false;
                fieldStart = true;
            } else if (c == '\n' || c == '\r') {
                if (c == '\r' && next == '\n') {
                    i++;
                }
                fields.add(fieldValue(field, fieldQuoted, unquotedEmptyIsNull));
                field.setLength(0);
                records.add(new Record(fields, quoted, false));
                fields = new ArrayList<>();
                quoted = false;
                fieldQuoted = false;
                fieldStart = true;
            } else {
                field.append(c);
                fieldStart = false;
            }
        }

        fields.add(fieldValue(field, fieldQuoted, unquotedEmptyIsNull));
        records.add(new Record(fields, quoted, inQuotes));
        return records;
    }

    private static String fieldValue(StringBuilder field, boolean quoted, boolean unquotedEmptyIsNull) {
        return unquotedEmptyIsNull && !quoted && field.isEmpty() ? null : field.toString();
    }
}
