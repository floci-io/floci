package io.floci.aws.services.redshift.proxy;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.redshift.proxy.S3CopySimulator.S3TransferException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectReader;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The JSONPath expressions of a {@code COPY ... JSON 's3://jsonpaths_file'}, one per target column in column order
 * (<a href="https://docs.aws.amazon.com/redshift/latest/dg/copy-parameters-data-format.html#copy-json-jsonpaths">
 * Amazon Redshift</a>).
 */
final class JsonPaths {

    private static final String SQLSTATE_INVALID_FILE = "XX000";
    private static final String SQLSTATE_BAD_RECORD = "22P04";
    /** Trailing tokens fail the read: "Any characters except white space exist outside the object". */
    private static final ObjectReader FILE_READER = JacksonConfig.jsonMapper().reader()
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final String INDEX = "\\[(?<index>\\d{1,9})]";
    private static final Pattern DOT_STEP = Pattern.compile("\\.(?<name>[^.\\[\\]*']+)|" + INDEX);
    private static final Pattern BRACKET_STEP = Pattern.compile("\\['(?<name>[^']+)']|" + INDEX);

    /**
     * A JSONPaths file that cannot be used. It stops a whole COPY job instead of marking one data file as failed, so
     * that the job loads the same data once the JSONPaths file is fixed.
     */
    static final class InvalidFileException extends S3TransferException {
        private InvalidFileException(String message, Throwable cause) {
            super(SQLSTATE_INVALID_FILE, message, cause);
        }
    }

    /** One step into a value: a member of an object, or an element of an array when {@code name} is null. */
    private record Step(String name, int index) {
    }

    private final List<List<Step>> columns;

    private JsonPaths(List<List<Step>> columns) {
        this.columns = columns;
    }

    /**
     * Reads a JSONPaths file. Empty when its object has no {@code jsonpaths} key: COPY then "ignores jsonpaths_file and
     * uses the 'auto' argument instead".
     */
    static Optional<JsonPaths> parse(byte[] file) {
        JsonNode root;
        try {
            root = FILE_READER.readTree(file);
        } catch (JacksonException e) {
            throw invalidFile("The JSONPaths file is not a single well-formed JSON object: " + e.getOriginalMessage(), e);
        }
        if (!root.isObject()) {
            throw invalidFile("The JSONPaths file must contain a single JSON object", null);
        }
        JsonNode paths = root.get("jsonpaths");
        if (paths == null) {
            return Optional.empty();
        }
        if (!paths.isArray()) {
            throw invalidFile("The value of jsonpaths must be an array of JSONPath expressions", null);
        }
        List<String> expressions = new ArrayList<>();
        List<Pattern> notations = new ArrayList<>(List.of(DOT_STEP, BRACKET_STEP));
        for (JsonNode path : paths) {
            if (!path.isString() || JsonNodes.asText(path).isEmpty()) {
                throw invalidFile("A JSONPath expression must be a string that is not empty", null);
            }
            String expression = JsonNodes.asText(path);
            notations.removeIf(notation -> steps(expression, notation) == null);
            if (notations.isEmpty()) {
                throw invalidFile("Invalid JSONPath format. Supported notations are 'dot-notation' and "
                        + "'bracket-notation', and a file cannot mix them: " + expression, null);
            }
            expressions.add(expression);
        }
        return Optional.of(new JsonPaths(expressions.stream()
                .map(expression -> steps(expression, notations.getFirst())).toList()));
    }

    /**
     * The steps of an expression, or null when it is not in this notation. Both notations write an index as {@code [0]}
     * and the whole record, which has no steps, as {@code $}.
     */
    private static List<Step> steps(String expression, Pattern notation) {
        if (expression.charAt(0) != '$') {
            return null;
        }
        List<Step> steps = new ArrayList<>();
        Matcher step = notation.matcher(expression);
        int end = 1;
        while (end < expression.length()) {
            if (!step.region(end, expression.length()).lookingAt()) {
                return null;
            }
            steps.add(step.group("name") != null ? new Step(step.group("name"), 0)
                    : new Step(null, Integer.parseInt(step.group("index"))));
            end = step.end();
        }
        return List.copyOf(steps);
    }

    /** Refuses a file with another number of expressions than there are columns to load. */
    void requireOnePerColumn(int columnCount) {
        if (columns.size() != columnCount) {
            throw invalidFile("Number of jsonpaths and the number of columns should match. JSONPath size: "
                    + columns.size() + ", Number of columns in table or column list: " + columnCount, null);
        }
    }

    /**
     * The value {@code record} has for a column. An object member that is not there is null, which loads as NULL, and an
     * array element that is not there fails the record.
     */
    JsonNode value(JsonNode record, int column) {
        JsonNode value = record;
        for (Step step : columns.get(column)) {
            if (step.name() == null) {
                value = value == null || !value.isArray() ? null : value.get(step.index());
                if (value == null) {
                    throw new S3TransferException(SQLSTATE_BAD_RECORD,
                            "Invalid JSONPath format: Not an array or index out of range", null);
                }
            } else if (value != null) {
                value = value.get(step.name());
            }
        }
        return value;
    }

    static InvalidFileException invalidFile(String message, Throwable cause) {
        return new InvalidFileException(message, cause);
    }
}
