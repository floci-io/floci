package io.floci.aws.services.securityhub;

import io.floci.aws.services.securityhub.model.SecurityHubAutomationRule;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.List;

/**
 * The enabled automation rules of an account, in the order they apply. Each one looks at the finding its provider sent,
 * not at what the rules before it made of it.
 *
 * @see <a href="https://docs.aws.amazon.com/securityhub/latest/userguide/automation-rules.html">Automation rules</a>
 */
final class FindingRules {

    private final List<Rule> rules;

    private record Rule(FindingFilters criteria, JsonNode update, boolean terminal) {
    }

    FindingRules(List<SecurityHubAutomationRule> rules) {
        this.rules = rules.stream().map(rule -> new Rule(
                FindingFilters.of(rule.criteria(), FindingFilters.Use.AUTOMATION_RULE),
                rule.actions().path(0).path("FindingFieldsUpdate"), rule.terminal())).toList();
    }

    boolean isEmpty() {
        return rules.isEmpty();
    }

    /** Changes {@code finding} as the rules matching {@code original} say. */
    void apply(JsonNode original, ObjectNode finding, Instant now) {
        for (Rule rule : rules) {
            if (rule.criteria().matches(original, now)) {
                rule.update().properties().forEach(field ->
                        update(finding, field.getKey(), field.getValue(), now));
                if (rule.terminal()) {
                    return;
                }
            }
        }
    }

    private static void update(ObjectNode finding, String field, JsonNode value, Instant now) {
        if ("Severity".equals(field)) {
            ObjectNode severity = finding.withObject("Severity");
            if (value.hasNonNull("Label") || value.hasNonNull("Normalized")) {
                severity.remove(List.of("Label", "Normalized"));
            }
            severity.setAll((ObjectNode) value);
            SecurityHubFindingsService.normalizeSeverity(severity);
            return;
        }
        finding.set(field, value.deepCopy());
        if ("Note".equals(field)) {
            finding.withObject("Note").put("UpdatedAt", now.toString());
        }
    }
}
