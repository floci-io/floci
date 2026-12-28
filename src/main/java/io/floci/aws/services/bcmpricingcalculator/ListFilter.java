package io.floci.aws.services.bcmpricingcalculator;

import java.util.List;
import java.util.function.BiPredicate;
import java.util.function.Function;

/** One filter of a list request: an item matches when any of the values matches its attribute {@code name}. */
record ListFilter(String name, List<String> values, String matchOption) {

    /** Whether the item whose attributes {@code attribute} gives, null for one it lacks, matches every filter. */
    static boolean allMatch(List<ListFilter> filters, Function<String, String> attribute) {
        return filters.stream().allMatch(filter -> filter.matches(attribute.apply(filter.name)));
    }

    private boolean matches(String held) {
        BiPredicate<String, String> match = switch (matchOption == null ? "EQUALS" : matchOption) {
            case "STARTS_WITH" -> String::startsWith;
            case "CONTAINS" -> String::contains;
            default -> String::equals;
        };
        return held != null && values.stream().anyMatch(value -> match.test(held, value));
    }
}
