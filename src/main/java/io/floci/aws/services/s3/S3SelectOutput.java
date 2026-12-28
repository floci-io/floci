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
        // Read by path: InputSerialization names its own delimiters with the same elements.
        Map<String, List<String>> values = XmlParser.valuesAt(requestXml, List.of(FIELD_DELIMITER, RECORD_DELIMITER));
        if (values == null) {
            return defaults;
        }
        return new S3SelectOutput(format, first(values, FIELD_DELIMITER, defaults.fieldDelimiter()),
                first(values, RECORD_DELIMITER, defaults.recordDelimiter()));
    }

    private static String first(Map<String, List<String>> values, String path, String defaultValue) {
        List<String> found = values.get(path);
        return found == null || found.getFirst().isEmpty() ? defaultValue : found.getFirst();
    }

    /** {@code value} as a CSV field, in quotation marks only when it holds a delimiter, a quote or a line break. */
    String csvField(String value) {
        return CsvFields.escape(value, fieldDelimiter, recordDelimiter);
    }
}
