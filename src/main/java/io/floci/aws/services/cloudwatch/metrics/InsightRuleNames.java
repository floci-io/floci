package io.floci.aws.services.cloudwatch.metrics;

import java.util.Optional;
import java.util.regex.Pattern;

/** The names Contributor Insights takes for a rule, and its words for the others. */
final class InsightRuleNames {

    static final String INVALID = "INVALID_RULE_NAME";
    static final String MISSING = "MISSING_RULE_NAME: The RuleName parameter must be present.";
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9\\-\\_\\.]{0,126}[A-Za-z0-9]");

    private InsightRuleNames() {
    }

    /** What is wrong with {@code name}, or empty when a rule can have it. */
    static Optional<String> refusal(String name) {
        if (name.isEmpty()) {
            return Optional.of("RuleName cannot be an empty string.");
        }
        return NAME.matcher(name).matches() ? Optional.empty()
                : Optional.of("RuleName \"" + name + "\" does not match the pattern: " + NAME.pattern());
    }
}
