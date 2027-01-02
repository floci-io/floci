package io.floci.aws.services.ce;

import io.quarkus.runtime.annotations.RegisterForReflection;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * A cost category: its definitions in the order they take effect, each categorizing the costs of its own months, and
 * its tags. A deleted one keeps the definitions of the months before its deletion, which Cost Explorer still shows it
 * in.
 */
@RegisterForReflection
record CostCategory(String name, String arn, List<Definition> definitions, Map<String, String> tags) {

    /**
     * The rules in effect from the first day of one month to {@code endsBefore}, the first day of another, or onwards
     * when that is null.
     */
    @RegisterForReflection
    record Definition(Instant effectiveStart, Instant endsBefore, String ruleVersion, JsonNode rules,
                      String defaultValue, JsonNode splitChargeRules) {

        boolean covers(Instant when) {
            return !when.isBefore(effectiveStart) && (endsBefore == null || when.isBefore(endsBefore));
        }

        private Definition endingBefore(Instant month) {
            Instant end = endsBefore == null || month.isBefore(endsBefore) ? month : endsBefore;
            return new Definition(effectiveStart, end, ruleVersion, rules, defaultValue, splitChargeRules);
        }
    }

    Optional<Definition> definitionAt(Instant when) {
        return definitions.stream().filter(definition -> definition.covers(when)).findFirst();
    }

    /** Whether it has not been deleted: its last definition has no end. */
    boolean live() {
        return definitions.getLast().endsBefore() == null;
    }

    /** This category with {@code definition} in place of every rule in effect from its start on. */
    CostCategory redefined(Definition definition) {
        List<Definition> changed = definitionsBefore(definition.effectiveStart());
        changed.add(definition);
        return new CostCategory(name, arn, changed, tags);
    }

    /** This category ending before {@code month}, or empty when it was in effect in no month before it. */
    Optional<CostCategory> endedBefore(Instant month) {
        List<Definition> kept = definitionsBefore(month);
        return kept.isEmpty() ? Optional.empty() : Optional.of(new CostCategory(name, arn, kept, tags));
    }

    CostCategory taggedWith(Map<String, String> changed) {
        return new CostCategory(name, arn, definitions, changed);
    }

    private List<Definition> definitionsBefore(Instant month) {
        List<Definition> kept = new ArrayList<>();
        for (Definition definition : definitions) {
            if (definition.effectiveStart().isBefore(month)) {
                kept.add(definition.endingBefore(month));
            }
        }
        return kept;
    }
}
