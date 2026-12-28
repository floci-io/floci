package io.floci.aws.services.ce;

import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.UsageLine;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * The values an account's cost categories give usage, for one request: each category's rules in order, the first to
 * match giving the value, then its default value. A usage line takes the rules in effect when it starts, so a line
 * crossing months is split with {@link #byMonth} first.
 */
final class CostCategoryLookup {

    /** The account's categories by name, the live one of a name before any deleted one. */
    private final Map<String, List<CostCategory>> byName = new HashMap<>();
    /** The categories the rules of each category refer to, directly or through another. */
    private final Map<String, Set<String>> references = new HashMap<>();
    /** The categories being evaluated, each referred to by the one before it. */
    private final Deque<String> evaluating = new ArrayDeque<>();
    /** The values each line was given, by category. */
    private final Map<UsageLine, Map<String, String>> values = new IdentityHashMap<>();

    CostCategoryLookup(List<CostCategory> categories) {
        for (CostCategory category : categories) {
            List<CostCategory> named = byName.computeIfAbsent(category.name(), name -> new ArrayList<>());
            named.add(category.live() ? 0 : named.size(), category);
        }
        byName.keySet().forEach(name -> references.put(name, referencesOf(name)));
    }

    /** {@code lines} with each split at the months it crosses, or as they are when there is no category. */
    List<UsageLine> byMonth(List<UsageLine> lines) {
        if (byName.isEmpty()) {
            return lines;
        }
        List<UsageLine> split = new ArrayList<>();
        for (UsageLine line : lines) {
            if (!line.periodEnd().isAfter(line.periodStart())) {
                split.add(line);
                continue;
            }
            for (TimeBucketing.Bucket month : TimeBucketing.split(line.periodStart(), line.periodEnd(),
                    TimeBucketing.Granularity.MONTHLY)) {
                Instant start = line.periodStart().isAfter(month.start()) ? line.periodStart() : month.start();
                Instant end = line.periodEnd().isBefore(month.end()) ? line.periodEnd() : month.end();
                split.add(CostExplorerService.scaleToBucket(line, new TimeBucketing.Bucket(start, end)));
            }
        }
        return split;
    }

    private Set<String> referencesOf(String name) {
        Set<String> found = new HashSet<>();
        Deque<String> unread = new ArrayDeque<>(List.of(name));
        while (!unread.isEmpty()) {
            for (CostCategory category : byName.getOrDefault(unread.pop(), List.of())) {
                category.definitions().stream()
                        .flatMap(definition -> definition.rules().findValues("CostCategories").stream())
                        .map(reference -> JsonNodes.asText(reference.path("Key"), ""))
                        .filter(found::add).forEach(unread::push);
            }
        }
        return found;
    }

    /**
     * The value the category named {@code name} gives {@code line}, or null when it does not categorize it. Of two
     * categories that refer to each other neither has a value for the other's rules, whichever is asked for first.
     */
    String value(String name, UsageLine line) {
        String referring = evaluating.peek();
        if (referring != null && references.getOrDefault(name, Set.of()).contains(referring)) {
            return null;
        }
        Map<String, String> known = values.computeIfAbsent(line, key -> new HashMap<>());
        if (!known.containsKey(name)) {
            evaluating.push(name);
            String value = evaluate(name, line);
            evaluating.pop();
            known.put(name, value);
        }
        return known.get(name);
    }

    /** The names of the categories that give {@code line} a value. */
    Set<String> categorizing(UsageLine line) {
        Set<String> names = new TreeSet<>();
        for (String name : byName.keySet()) {
            if (value(name, line) != null) {
                names.add(name);
            }
        }
        return names;
    }

    private String evaluate(String name, UsageLine line) {
        Optional<CostCategory.Definition> definition = byName.getOrDefault(name, List.of()).stream()
                .flatMap(category -> category.definitionAt(line.periodStart()).stream()).findFirst();
        if (definition.isEmpty()) {
            return null;
        }
        for (JsonNode rule : definition.get().rules()) {
            String value = ruleValue(rule, line);
            if (value != null) {
                return value;
            }
        }
        return definition.get().defaultValue();
    }

    private String ruleValue(JsonNode rule, UsageLine line) {
        if (!CostCategoryRules.INHERITED_VALUE.equals(JsonNodes.asText(rule.path("Type"), ""))) {
            return FilterExpressionEvaluator.matches(rule.path("Rule"), line, this)
                    ? JsonNodes.asText(rule.path("Value")) : null;
        }
        JsonNode inherited = rule.path("InheritedValue");
        String dimension = JsonNodes.asText(inherited.path("DimensionName"));
        String value = CostCategoryRules.LINKED_ACCOUNT_NAME.equals(dimension)
                ? FilterExpressionEvaluator.dimensionValue(dimension, line)
                : line.tags() == null ? null : line.tags().get(JsonNodes.asText(inherited.path("DimensionKey")));
        return value == null || value.isEmpty() ? null : value;
    }
}
