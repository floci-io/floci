package io.floci.aws.core.common;

/** Writes the fields of a comma separated line; {@link CsvParser} reads them. */
public final class CsvFields {

    private CsvFields() {
    }

    /**
     * The field as a CSV line holds it: quoted, with its quotes doubled, when it holds a comma, a quote or a line
     * break, and empty for null.
     */
    public static String escape(String value) {
        if (value == null) {
            return "";
        }
        boolean quoted = value.indexOf(',') >= 0 || value.indexOf('"') >= 0 || value.indexOf('\n') >= 0
                || value.indexOf('\r') >= 0;
        return quoted ? "\"" + value.replace("\"", "\"\"") + "\"" : value;
    }
}
