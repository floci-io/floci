package io.floci.aws.services.aps;

import io.floci.aws.core.common.JsonNodes;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * A Random Cut Forest query: the PromQL a detector or a preview scores, and the forest's settings.
 *
 * <p>A detector gives them as its {@code randomCutForest} configuration. A preview gives them as the RCF pseudo function
 * the user guide's PreviewAnomalyDetector page documents, {@code RCF(<query>[,shingle size[,sample size[,ignore near
 * expected from above[,ignore near expected from below[,ignore near expected from above ratio[,ignore near expected from
 * below ratio]]]]]])}, any position but the query left empty for its default. The bounds and defaults are the model's
 * {@code RandomCutForestConfiguration}'s, which the page points to.
 *
 * <p>Either way the query "must be wrapped by a supported PromQL aggregation operator", the model's words, naming
 * {@link #AGGREGATIONS}: its outermost expression is one of them, with or without a {@code by} or {@code without}
 * clause. A {@code #} comment, which PromQL reads to the end of its line, counts as a space wherever it stands.
 */
record RandomCutForestQuery(String query, RcfSidecarClient.Settings settings) {

    static final Set<String> AGGREGATIONS = Set.of("avg", "count", "group", "max", "min", "quantile", "stddev",
            "stdvar", "sum");
    // The model's RandomCutForestConfiguration: shingleSize 2..1024, default 8; sampleSize 256..1024, default 256.
    static final int DEFAULT_SHINGLE_SIZE = 8;
    static final int DEFAULT_SAMPLE_SIZE = 256;
    static final int MIN_SHINGLE_SIZE = 2;
    static final int MIN_SAMPLE_SIZE = 256;
    static final int MAX_SIZE = 1024;

    private static final String FUNCTION = "RCF(";
    private static final int MAX_ARGUMENTS = 7;

    /** A query or its settings the forest cannot take; the message says which and why. */
    static final class InvalidException extends RuntimeException {
        InvalidException(String message) {
            super(message);
        }
    }

    /**
     * A detector's {@code configuration} union, as the generated request shapes checked it: its
     * {@code randomCutForest} member, the only one the model has.
     */
    static RandomCutForestQuery fromConfiguration(JsonNode configuration) {
        JsonNode forest = configuration.path("randomCutForest");
        String query = JsonNodes.asText(forest.path("query"));
        requireAggregation(query);
        JsonNode above = forest.path("ignoreNearExpectedFromAbove");
        JsonNode below = forest.path("ignoreNearExpectedFromBelow");
        return new RandomCutForestQuery(query, new RcfSidecarClient.Settings(
                JsonNodes.asInt(forest.path("shingleSize"), DEFAULT_SHINGLE_SIZE),
                JsonNodes.asInt(forest.path("sampleSize"), DEFAULT_SAMPLE_SIZE),
                number(above.get("amount")), number(below.get("amount")),
                number(above.get("ratio")), number(below.get("ratio"))));
    }

    /** The RCF pseudo function a preview's {@code query} parameter holds. */
    static RandomCutForestQuery fromPreview(String function) {
        String text = function == null ? "" : function.strip();
        int close = text.startsWith(FUNCTION) ? closingParenthesis(text, FUNCTION.length() - 1) : -1;
        if (close < 0) {
            throw new InvalidException("The query must be wrapped in the RCF function: RCF(<query>[,shingle size"
                    + "[,sample size[,ignore near expected from above[,ignore near expected from below[,ignore near "
                    + "expected from above ratio[,ignore near expected from below ratio]]]]]]).");
        }
        if (skipSpaces(text, close + 1) != text.length()) {
            throw new InvalidException("The RCF function must be the whole query.");
        }
        String inside = text.substring(FUNCTION.length(), close);
        List<String> arguments = topLevelArguments(inside);
        if (arguments.size() > MAX_ARGUMENTS) {
            throw new InvalidException("The RCF function takes at most " + MAX_ARGUMENTS + " arguments, the query and"
                    + " six settings; it was given " + arguments.size() + ".");
        }
        String query = arguments.get(0).strip();
        if (query.isEmpty()) {
            throw new InvalidException("The RCF function's first argument, the query, is required.");
        }
        requireAggregation(query);
        return new RandomCutForestQuery(query, new RcfSidecarClient.Settings(
                integer(arguments, 1, "shingle size", MIN_SHINGLE_SIZE, DEFAULT_SHINGLE_SIZE),
                integer(arguments, 2, "sample size", MIN_SAMPLE_SIZE, DEFAULT_SAMPLE_SIZE),
                amount(arguments, 3, "ignore near expected from above"),
                amount(arguments, 4, "ignore near expected from below"),
                amount(arguments, 5, "ignore near expected from above ratio"),
                amount(arguments, 6, "ignore near expected from below ratio")));
    }

    /** Refuses a query whose outermost expression is not one of {@link #AGGREGATIONS}. */
    static void requireAggregation(String query) {
        String text = query.strip();
        int start = skipSpaces(text, 0);
        int name = start;
        while (name < text.length() && Character.isLetter(text.charAt(name))) {
            name++;
        }
        boolean wrapped = AGGREGATIONS.contains(text.substring(start, name).toLowerCase(Locale.ROOT));
        int at = skipModifier(text, skipSpaces(text, name));
        if (wrapped && at < text.length() && text.charAt(at) == '(') {
            int close = closingParenthesis(text, at);
            wrapped = close > 0 && skipModifier(text, skipSpaces(text, close + 1)) == text.length();
        } else {
            wrapped = false;
        }
        if (!wrapped) {
            throw new InvalidException("A Random Cut Forest query must be wrapped by a supported PromQL aggregation "
                    + "operator: avg, count, group, max, min, quantile, stddev, stdvar or sum.");
        }
    }

    /** Past a {@code by (...)} or {@code without (...)} clause at {@code at}, and the spaces after it. */
    private static int skipModifier(String text, int at) {
        for (String modifier : List.of("by", "without")) {
            int end = at + modifier.length();
            if (text.regionMatches(true, at, modifier, 0, modifier.length())
                    && (end == text.length() || !Character.isLetterOrDigit(text.charAt(end)))) {
                int open = skipSpaces(text, end);
                if (open < text.length() && text.charAt(open) == '(') {
                    int close = closingParenthesis(text, open);
                    return close < 0 ? text.length() + 1 : skipSpaces(text, close + 1);
                }
            }
        }
        return at;
    }

    /** Past the spaces and comments at {@code at}. */
    private static int skipSpaces(String text, int at) {
        while (at < text.length()) {
            char c = text.charAt(at);
            if (c == '#') {
                at = endOfComment(text, at) + 1;
            } else if (Character.isWhitespace(c)) {
                at++;
            } else {
                break;
            }
        }
        return at;
    }

    /** The index of the last character of the comment opened at {@code open}: the end of its line, or the text's. */
    private static int endOfComment(String text, int open) {
        int newline = text.indexOf('\n', open);
        return newline < 0 ? text.length() - 1 : newline;
    }

    /**
     * The index of the parenthesis that closes the one at {@code open}, or -1 when none does; brackets and braces
     * nest, and a quoted string, in which an escape takes the next character, or a comment is passed whole.
     */
    static int closingParenthesis(String text, int open) {
        int depth = 0;
        for (int at = open; at < text.length(); at++) {
            char c = text.charAt(at);
            if (c == '"' || c == '\'' || c == '`') {
                at = endOfString(text, at);
                if (at < 0) {
                    return -1;
                }
            } else if (c == '#') {
                at = endOfComment(text, at);
            } else if (c == '(' || c == '[' || c == '{') {
                depth++;
            } else if (c == ')' || c == ']' || c == '}') {
                depth--;
                if (depth == 0) {
                    return c == ')' ? at : -1;
                }
            }
        }
        return -1;
    }

    /** The arguments of a call's inside, split at its commas outside any nesting, string or comment. */
    private static List<String> topLevelArguments(String inside) {
        List<String> arguments = new ArrayList<>();
        int depth = 0;
        int start = 0;
        for (int at = 0; at < inside.length(); at++) {
            char c = inside.charAt(at);
            if (c == '"' || c == '\'' || c == '`') {
                at = endOfString(inside, at);
                if (at < 0) {
                    throw new InvalidException("The RCF function's query has a string that is not closed.");
                }
            } else if (c == '#') {
                at = endOfComment(inside, at);
            } else if (c == '(' || c == '[' || c == '{') {
                depth++;
            } else if (c == ')' || c == ']' || c == '}') {
                depth--;
            } else if (c == ',' && depth == 0) {
                arguments.add(inside.substring(start, at));
                start = at + 1;
            }
        }
        arguments.add(inside.substring(start));
        return arguments;
    }

    /** The index of the quote that closes the string opened at {@code open}, or -1; a backtick string has no escapes. */
    private static int endOfString(String text, int open) {
        char quote = text.charAt(open);
        for (int at = open + 1; at < text.length(); at++) {
            char c = text.charAt(at);
            if (c == '\\' && quote != '`') {
                at++;
            } else if (c == quote) {
                return at;
            }
        }
        return -1;
    }

    private static int integer(List<String> arguments, int position, String name, int min, int fallback) {
        String text = position < arguments.size() ? arguments.get(position).strip() : "";
        if (text.isEmpty()) {
            return fallback;
        }
        int value;
        try {
            value = Integer.parseInt(text);
        } catch (NumberFormatException e) {
            throw new InvalidException("The RCF function's " + name + " must be a whole number: " + text);
        }
        if (value < min || value > MAX_SIZE) {
            throw new InvalidException("The RCF function's " + name + " must be from " + min + " to " + MAX_SIZE
                    + ": " + value);
        }
        return value;
    }

    private static Double amount(List<String> arguments, int position, String name) {
        String text = position < arguments.size() ? arguments.get(position).strip() : "";
        if (text.isEmpty()) {
            return null;
        }
        double value;
        try {
            value = Double.parseDouble(text);
        } catch (NumberFormatException e) {
            throw new InvalidException("The RCF function's " + name + " must be a number: " + text);
        }
        if (!Double.isFinite(value) || value < 0) {
            throw new InvalidException("The RCF function's " + name + " must be a finite number of at least 0: "
                    + text);
        }
        return value;
    }

    private static Double number(JsonNode value) {
        return value == null || value.isNull() ? null : JsonNodes.doubleValue(value);
    }
}
