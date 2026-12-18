package io.floci.aws.services.glue;

import com.google.re2j.Pattern;
import com.google.re2j.PatternSyntaxException;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.Re2jRegex;

/** Bounded RE2 expression compiler and full-name matcher for Glue GetTables Expression. */
final class GlueTableExpression {

    static final int MAX_LENGTH = 2048;
    private static final long MAX_COMPILED_SIZE = 10_000L;
    private static final int MAX_NESTING_DEPTH = 1000;

    private final Pattern pattern;
    private final String tokenScope;

    private GlueTableExpression(Pattern pattern, String tokenScope) {
        this.pattern = pattern;
        this.tokenScope = tokenScope;
    }

    static GlueTableExpression compile(String expression) {
        if (expression == null || expression.isEmpty()) {
            return null;
        }
        if (expression.length() > MAX_LENGTH) {
            throw new AwsException("InvalidInputException",
                    "Invalid table expression: expression is too long", 400);
        }
        try {
            Re2jRegex.size(expression, MAX_COMPILED_SIZE, MAX_NESTING_DEPTH);
        } catch (IllegalArgumentException e) {
            throw new AwsException("InvalidInputException",
                    "Invalid table expression: " + e.getMessage(), 400);
        }
        try {
            return new GlueTableExpression(Pattern.compile(expression), Digests.sha256Hex(expression));
        } catch (PatternSyntaxException e) {
            throw new AwsException("InvalidInputException",
                    "Invalid table expression: " + e.getDescription(), 400);
        }
    }

    boolean matches(String tableName) {
        return tableName != null && pattern.matcher(tableName).matches();
    }

    String tokenScope() {
        return tokenScope;
    }
}
