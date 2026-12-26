package io.floci.aws.services.redshift.spectrum;

import io.floci.aws.core.common.JacksonConfig;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.cfg.JsonNodeFeature;
import tools.jackson.databind.node.BooleanNode;
import tools.jackson.databind.node.DecimalNode;
import tools.jackson.databind.node.StringNode;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * The payloads Redshift ML exchanges with a remote-inference endpoint. Scalar arguments travel as {@code text/csv},
 * one row per line with NULL as an empty field, and scalar results come back as one unquoted value per line. A
 * {@code SUPER} argument or result is {@code application/json} when {@code MAX_BATCH_ROWS} is 1, a single document
 * per invocation, and otherwise {@code application/jsonlines}, one document per line.
 */
final class RedshiftMlPayloads {
    private static final String CSV = "text/csv";
    private static final String JSON_DOCUMENT = "application/json";
    private static final String JSON_LINES = "application/jsonlines";
    private static final String SUPER_TYPE = "pg_catalog.super";
    private static final String RESULT_ERROR = "22P02";
    private static final String INVOCATION_ERROR = "XX000";
    private static final int MAX_SCALE = 1_000;
    // floats stay exact: a SUPER number read as a double would lose digits, and stripping zeroes loses scale
    private static final ObjectMapper JSON = JacksonConfig.jsonMapperBuilder()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .disable(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES)
            .build();

    private RedshiftMlPayloads() {
    }

    static String contentType(ModelBinding model) {
        return takesSuper(model) ? superFormat(model) : CSV;
    }

    static String accept(ModelBinding model) {
        return returnsSuper(model) ? superFormat(model) : CSV;
    }

    private static String superFormat(ModelBinding model) {
        return model.maxBatchRows() == 1 ? JSON_DOCUMENT : JSON_LINES;
    }

    private static boolean takesSuper(ModelBinding model) {
        return model.argumentTypes().contains(SUPER_TYPE);
    }

    private static boolean returnsSuper(ModelBinding model) {
        return SUPER_TYPE.equals(model.returnType());
    }

    /** One argument row as the text of its line of the request. */
    static String encode(ModelBinding model, List<String> row) {
        if (row == null || row.size() != model.argumentTypes().size()) {
            throw new SpectrumSqlException(INVOCATION_ERROR, "A call of " + model.functionName() + " has "
                    + (row == null ? 0 : row.size()) + " values for " + model.argumentTypes().size()
                    + " arguments");
        }
        if (takesSuper(model)) {
            String value = row.getFirst();
            // reserialized, so a document printed over several lines still takes one
            return value == null ? "null" : parse(value, "The SUPER argument of " + model.functionName()).toString();
        }
        return String.join(",", row.stream().map(RedshiftMlPayloads::csvField).toList());
    }

    private static String csvField(String value) {
        if (value == null) {
            return "";
        }
        boolean quoted = value.indexOf(',') >= 0 || value.indexOf('"') >= 0 || value.indexOf('\n') >= 0
                || value.indexOf('\r') >= 0;
        return quoted ? "\"" + value.replace("\"", "\"\"") + "\"" : value;
    }

    /** The results a response body holds, as the text of each value or null for SQL NULL. */
    static List<String> decode(ModelBinding model, String body) {
        String source = "The response of the SageMaker endpoint " + model.endpointName();
        if (!returnsSuper(model)) {
            return csvLines(body).stream().map(line -> scalar(model, line)).toList();
        }
        List<String> documents = model.maxBatchRows() == 1 ? List.of(body)
                : lines(body).stream().filter(line -> !line.isBlank()).toList();
        List<String> results = new ArrayList<>(documents.size());
        for (String document : documents) {
            JsonNode value = parse(document, source);
            results.add(value.isNull() ? null : value.toString());
        }
        return results;
    }

    /**
     * An empty line is an empty result, and one final newline ends the last line. It never stands for a further empty
     * result, which would hide a response one row short.
     */
    private static List<String> csvLines(String body) {
        List<String> lines = lines(body);
        return lines.size() > 1 && lines.getLast().isEmpty() ? lines.subList(0, lines.size() - 1) : lines;
    }

    private static List<String> lines(String body) {
        return Arrays.asList(body.split("\r?\n", -1));
    }

    private static String scalar(ModelBinding model, String line) {
        String base = ExternalFunctionTypes.base(model.returnType());
        boolean character = switch (base) {
            case "character", "character varying", "text" -> true;
            default -> false;
        };
        if (character) {
            return line;
        }
        String text = line.trim();
        if (text.isEmpty()) {
            return null;
        }
        try {
            return ExternalFunctionValues.fromJson(base, typed(base, text));
        } catch (NumberFormatException | SpectrumSqlException e) {
            throw new SpectrumSqlException(RESULT_ERROR, "The SageMaker endpoint " + model.endpointName()
                    + " returned \"" + text + "\", which is not a valid " + base);
        }
    }

    private static JsonNode typed(String base, String text) {
        return switch (base) {
            case "smallint", "integer", "bigint", "numeric" -> "NaN".equalsIgnoreCase(text)
                    ? StringNode.valueOf("NaN") : DecimalNode.valueOf(decimal(text));
            // Python prints the non-finite values as nan and inf
            case "real", "double precision" -> switch (text.toLowerCase(Locale.ROOT)) {
                case "nan" -> StringNode.valueOf("NaN");
                case "inf", "infinity" -> StringNode.valueOf("Infinity");
                case "-inf", "-infinity" -> StringNode.valueOf("-Infinity");
                default -> DecimalNode.valueOf(decimal(text));
            };
            case "boolean" -> switch (text.toLowerCase(Locale.ROOT)) {
                case "t", "true", "1" -> BooleanNode.TRUE;
                case "f", "false", "0" -> BooleanNode.FALSE;
                default -> StringNode.valueOf(text);
            };
            default -> StringNode.valueOf(text);
        };
    }

    /** Refuses an exponent no Redshift type holds, which writing the number out in full would expand. */
    private static BigDecimal decimal(String text) {
        BigDecimal value = new BigDecimal(text);
        if (Math.abs((long) value.scale()) > MAX_SCALE) {
            throw new NumberFormatException("Exponent out of range");
        }
        return value;
    }

    private static JsonNode parse(String document, String source) {
        try {
            JsonNode value = JSON.readTree(document);
            if (value == null || value.isMissingNode()) {
                throw new SpectrumSqlException(INVOCATION_ERROR, source + " is empty");
            }
            return value;
        } catch (JacksonException e) {
            throw new SpectrumSqlException(INVOCATION_ERROR, source + " is not JSON: " + e.getOriginalMessage());
        }
    }
}
