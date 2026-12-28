package io.floci.aws.services.s3;

import io.floci.aws.core.common.CsvFields;
import io.floci.aws.core.common.XmlParser;

import java.util.List;
import java.util.Map;

/**
 * How the records of an S3 Select result are written: {@code format} is {@code CSV} or {@code JSON}, and the
 * delimiters are those of the request's {@code CSVOutput}, which a JSON result does not have.
 */
record S3SelectOutput(String format, String fieldDelimiter, String recordDelimiter) {

    private static final String FIELD_DELIMITER = "OutputSerialization.CSV.FieldDelimiter";
    private static final String RECORD_DELIMITER = "OutputSerialization.CSV.RecordDelimiter";

    /** A {@code format} result with the default delimiters. */
    static S3SelectOutput of(String format) {
        return new S3SelectOutput(format, ",", "\n");
    }

    /** A {@code format} result with the delimiters {@code requestXml} names; one left out or empty is the default. */
    static S3SelectOutput of(String format, String requestXml) {
        S3SelectOutput defaults = of(format);
        return new S3SelectOutput(format, delimiter(requestXml, FIELD_DELIMITER, defaults.fieldDelimiter()),
                delimiter(requestXml, RECORD_DELIMITER, defaults.recordDelimiter()));
    }

    /**
     * The delimiter {@code requestXml} names at {@code path}, or {@code defaultValue} when it is left out or empty.
     * Read by path: InputSerialization and OutputSerialization name their delimiters with the same elements.
     */
    static String delimiter(String requestXml, String path, String defaultValue) {
        Map<String, List<String>> values = XmlParser.valuesAt(requestXml, List.of(path));
        List<String> found = values == null ? null : values.get(path);
        return found == null || found.getFirst().isEmpty() ? defaultValue : found.getFirst();
    }

    /** {@code value} as a CSV field, in quotation marks only when it holds a delimiter, a quote or a line break. */
    String csvField(String value) {
        return CsvFields.escape(value, fieldDelimiter, recordDelimiter);
    }
}
