package io.floci.aws.core.common;

import java.util.Arrays;

/** Writes the fields of a delimited line; {@link CsvParser} reads them. */
public final class CsvFields {

    private CsvFields() {
    }

    /**
     * The field as a CSV line holds it: quoted, with its quotes doubled, when it holds a comma, a quote or a line
     * break, and empty for null.
     */
    public static String escape(String value) {
        return escape(value, ",");
    }

    /** As {@link #escape(String)}, for a file whose fields and records {@code delimiters} separate, not commas. */
    public static String escape(String value, String... delimiters) {
        if (value == null) {
            return "";
        }
        boolean quoted = value.indexOf('"') >= 0 || value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0
                || Arrays.stream(delimiters).anyMatch(value::contains);
        return quoted ? "\"" + value.replace("\"", "\"\"") + "\"" : value;
    }
}
