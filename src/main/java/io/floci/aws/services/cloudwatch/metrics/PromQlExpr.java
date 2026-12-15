package io.floci.aws.services.cloudwatch.metrics;

import java.util.List;

/**
 * A PromQL expression as Prometheus 3 parses one: a literal, a selector, a call, an aggregation, a unary or binary
 * operation, or a subquery, with the {@code offset} and {@code @} modifiers a selector or subquery takes.
 */
sealed interface PromQlExpr {

    /** The type an expression evaluates to. */
    enum Type {
        SCALAR, STRING, INSTANT_VECTOR, RANGE_VECTOR;

        String text() {
            return switch (this) {
                case SCALAR -> "scalar";
                case STRING -> "string";
                case INSTANT_VECTOR -> "instant vector";
                case RANGE_VECTOR -> "range vector";
            };
        }
    }

    Type type();

    /**
     * The time an {@code @} modifier pins evaluation to: a Unix time in milliseconds, or the query's {@code start()}
     * or {@code end()}.
     */
    record At(Long millis, boolean start, boolean end) {
    }

    record NumberLiteral(double value) implements PromQlExpr {
        @Override
        public Type type() {
            return Type.SCALAR;
        }
    }

    record StringLiteral(String value) implements PromQlExpr {
        @Override
        public Type type() {
            return Type.STRING;
        }
    }

    /** A series selector, evaluated {@code offsetMillis} before the evaluation time or at {@code at}. */
    record VectorSelector(PromQlSelector selector, long offsetMillis, At at) implements PromQlExpr {
        @Override
        public Type type() {
            return Type.INSTANT_VECTOR;
        }
    }

    record MatrixSelector(VectorSelector vector, long rangeMillis) implements PromQlExpr {
        @Override
        public Type type() {
            return Type.RANGE_VECTOR;
        }
    }

    /** {@code expr[range:step]}, a step of zero meaning the default resolution. */
    record Subquery(PromQlExpr expr, long rangeMillis, long stepMillis, long offsetMillis, At at)
            implements PromQlExpr {
        @Override
        public Type type() {
            return Type.RANGE_VECTOR;
        }
    }

    record Paren(PromQlExpr expr) implements PromQlExpr {
        @Override
        public Type type() {
            return expr.type();
        }
    }

    record Unary(boolean negate, PromQlExpr expr) implements PromQlExpr {
        @Override
        public Type type() {
            return expr.type();
        }
    }

    /** Which labels two vectors are matched on, and which side may have many series to one ({@code group_*}). */
    record Matching(boolean on, List<String> labels, Card card, List<String> include) {

        enum Card {
            ONE_TO_ONE, MANY_TO_ONE, ONE_TO_MANY, MANY_TO_MANY
        }
    }

    record Binary(String op, PromQlExpr lhs, PromQlExpr rhs, boolean returnBool, Matching matching)
            implements PromQlExpr {
        @Override
        public Type type() {
            return lhs.type() == Type.SCALAR && rhs.type() == Type.SCALAR ? Type.SCALAR : Type.INSTANT_VECTOR;
        }
    }

    record Aggregate(String op, PromQlExpr expr, PromQlExpr param, List<String> grouping, boolean without)
            implements PromQlExpr {
        @Override
        public Type type() {
            return Type.INSTANT_VECTOR;
        }
    }

    record Call(PromQlFunctions.Function function, List<PromQlExpr> args) implements PromQlExpr {
        @Override
        public Type type() {
            return function.returns();
        }
    }
}
