package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.services.cloudwatch.metrics.PromQlExpr.Type;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The PromQL functions Floci evaluates, with the argument and return types Prometheus 3.0 gives them
 * ({@code promql/parser/functions.go}): every function that is not experimental, which Prometheus serves only behind
 * {@code --enable-feature=promql-experimental-functions}, and the histogram functions {@code histogram_count},
 * {@code histogram_sum}, {@code histogram_avg}, {@code histogram_stddev}, {@code histogram_stdvar},
 * {@code histogram_quantile} and {@code histogram_fraction}, with the signatures Prometheus v3.16 gives them.
 */
final class PromQlFunctions {

    /**
     * A function's signature: its arguments' types, how many trailing ones may be left out ({@code optional}), or with
     * {@code variadic} any number of the last one's type, and the type it returns.
     */
    record Function(String name, List<Type> args, int optional, boolean variadic, Type returns) {
    }

    private static final Map<String, Function> FUNCTIONS = new HashMap<>();

    static {
        for (String name : List.of("abs", "absent", "acos", "acosh", "asin", "asinh", "atan", "atanh", "ceil", "cos",
                "cosh", "deg", "exp", "floor", "histogram_avg", "histogram_count", "histogram_stddev",
                "histogram_stdvar", "histogram_sum", "ln", "log10", "log2", "rad", "sgn", "sin", "sinh", "sort",
                "sort_desc", "sqrt", "tan", "tanh", "timestamp")) {
            add(name, List.of(Type.INSTANT_VECTOR), 0, false, Type.INSTANT_VECTOR);
        }
        for (String name : List.of("absent_over_time", "avg_over_time", "changes", "count_over_time", "delta",
                "deriv", "idelta", "increase", "irate", "last_over_time", "max_over_time", "min_over_time",
                "present_over_time", "rate", "resets", "stddev_over_time", "stdvar_over_time", "sum_over_time")) {
            add(name, List.of(Type.RANGE_VECTOR), 0, false, Type.INSTANT_VECTOR);
        }
        for (String name : List.of("day_of_month", "day_of_week", "day_of_year", "days_in_month", "hour", "minute",
                "month", "year")) {
            add(name, List.of(Type.INSTANT_VECTOR), 1, false, Type.INSTANT_VECTOR);
        }
        add("clamp", List.of(Type.INSTANT_VECTOR, Type.SCALAR, Type.SCALAR), 0, false, Type.INSTANT_VECTOR);
        add("clamp_max", List.of(Type.INSTANT_VECTOR, Type.SCALAR), 0, false, Type.INSTANT_VECTOR);
        add("clamp_min", List.of(Type.INSTANT_VECTOR, Type.SCALAR), 0, false, Type.INSTANT_VECTOR);
        add("histogram_fraction", List.of(Type.SCALAR, Type.SCALAR, Type.INSTANT_VECTOR), 0, false,
                Type.INSTANT_VECTOR);
        add("histogram_quantile", List.of(Type.SCALAR, Type.INSTANT_VECTOR), 0, false, Type.INSTANT_VECTOR);
        add("label_join", List.of(Type.INSTANT_VECTOR, Type.STRING, Type.STRING, Type.STRING), 0, true,
                Type.INSTANT_VECTOR);
        add("label_replace", List.of(Type.INSTANT_VECTOR, Type.STRING, Type.STRING, Type.STRING, Type.STRING), 0,
                false, Type.INSTANT_VECTOR);
        add("pi", List.of(), 0, false, Type.SCALAR);
        add("predict_linear", List.of(Type.RANGE_VECTOR, Type.SCALAR), 0, false, Type.INSTANT_VECTOR);
        add("quantile_over_time", List.of(Type.SCALAR, Type.RANGE_VECTOR), 0, false, Type.INSTANT_VECTOR);
        add("round", List.of(Type.INSTANT_VECTOR, Type.SCALAR), 1, false, Type.INSTANT_VECTOR);
        add("scalar", List.of(Type.INSTANT_VECTOR), 0, false, Type.SCALAR);
        add("time", List.of(), 0, false, Type.SCALAR);
        add("vector", List.of(Type.SCALAR), 0, false, Type.INSTANT_VECTOR);
    }

    private PromQlFunctions() {
    }

    private static void add(String name, List<Type> args, int optional, boolean variadic, Type returns) {
        FUNCTIONS.put(name, new Function(name, args, optional, variadic, returns));
    }

    static Optional<Function> named(String name) {
        return Optional.ofNullable(FUNCTIONS.get(name));
    }
}
