package io.floci.aws.services.glue;

import com.google.re2j.Pattern;
import com.google.re2j.PatternSyntaxException;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.Re2jRegex;

import java.util.ArrayList;
import java.util.List;

/**
 * The table name pattern of Glue's GetTables Expression, as AWS reads it, which Floci's Athena ListTableMetadata
 * shares: each {@code |} divides it into patterns of their own, inside a group too, each {@code *} stands for any
 * characters, and the rest of a pattern is a regular expression for the whole name, in its case. A {@code *} or
 * {@code |} that is escaped or in a character class stays literal. Matched with RE2, whose size is bounded here and
 * which does not backtrack.
 */
final class GlueTableExpression {

    static final int MAX_LENGTH = 2048;
    private static final long MAX_COMPILED_SIZE = 10_000L;
    private static final int MAX_NESTING_DEPTH = 1000;
    private static final String REFUSAL_PREFIX = "Invalid table expression: ";

    private final List<Pattern> patterns;
    private final String tokenScope;

    private GlueTableExpression(List<Pattern> patterns, String tokenScope) {
        this.patterns = patterns;
        this.tokenScope = tokenScope;
    }

    static GlueTableExpression compile(String expression) {
        if (expression == null || expression.isEmpty()) {
            return null;
        }
        if (expression.length() > MAX_LENGTH) {
            throw refused(REFUSAL_PREFIX + "expression is too long");
        }
        List<Pattern> patterns = new ArrayList<>();
        long size = 0;
        for (String regex : regexes(expression)) {
            try {
                size += Re2jRegex.size(regex, MAX_COMPILED_SIZE - size, MAX_NESTING_DEPTH);
            } catch (IllegalArgumentException e) {
                throw refused(REFUSAL_PREFIX + e.getMessage());
            }
            try {
                patterns.add(Pattern.compile(regex));
            } catch (PatternSyntaxException e) {
                throw refused(syntaxError(regex, e));
            }
        }
        return new GlueTableExpression(patterns, Digests.sha256Hex(expression));
    }

    /** The regular expression of each pattern in the expression. */
    private static List<String> regexes(String expression) {
        List<String> regexes = new ArrayList<>();
        StringBuilder regex = new StringBuilder();
        int i = 0;
        while (i < expression.length()) {
            int end = Re2jRegex.literalOrClassEnd(expression, i);
            if (end > i) {
                regex.append(expression, i, end);
                i = end;
                continue;
            }
            char c = expression.charAt(i++);
            switch (c) {
                case '|' -> {
                    regexes.add(regex.toString());
                    regex.setLength(0);
                }
                case '*' -> regex.append(".*");
                default -> regex.append(c);
            }
        }
        regexes.add(regex.toString());
        return regexes;
    }

    /**
     * Glue answers a malformed pattern with the message of Java's own compiler. A pattern Java accepts and RE2 does
     * not, such as one with a lookahead, gets RE2's.
     */
    private static String syntaxError(String regex, PatternSyntaxException re2Error) {
        try {
            java.util.regex.Pattern.compile(regex); // Clashes with the RE2 Pattern that matches the names.
        } catch (java.util.regex.PatternSyntaxException e) {
            return e.getMessage().replace(System.lineSeparator(), "\n");
        }
        return REFUSAL_PREFIX + re2Error.getDescription();
    }

    private static AwsException refused(String message) {
        return new AwsException("InvalidInputException", message, 400);
    }

    boolean matches(String tableName) {
        return tableName != null && patterns.stream().anyMatch(pattern -> pattern.matcher(tableName).matches());
    }

    String tokenScope() {
        return tokenScope;
    }
}
