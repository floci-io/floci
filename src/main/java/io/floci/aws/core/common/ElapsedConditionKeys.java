package io.floci.aws.core.common;

import tools.jackson.databind.JsonNode;

import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The condition keys holding the time since a date of the record of the resource a request acts on, and the
 * operations whose use that record holds, as {@code tools/aws/regen_request_condition_keys.py} generates them from the
 * AWS Service Reference, pinned botocore and the KMS developer guide ({@code elapsedKeys}):
 * {@code kms:TrailingDaysWithoutKeyUsage}, the whole days since the last use of a key, as GetKeyLastUsage records it.
 */
public final class ElapsedConditionKeys {

    /**
     * A formula the guide gives a key: the member of the record it counts from, and the resources it is for, those used
     * since tracking started ({@code used}) or those not, created {@code on or after} or {@code before} the date the
     * member {@code than} holds.
     */
    record Formula(String member, boolean used, String created, String than) {}

    /**
     * A key holding the time since a date of the record: the actions taking it, the unit it counts whole ones of, the
     * member of the record holding the date the resource was created, and its formulas.
     */
    record Elapsed(String key, ChronoUnit unit, String createdMember, List<Formula> formulas) {

        /** The members of the record the formulas read. */
        Set<String> members() {
            Set<String> members = new LinkedHashSet<>();
            members.add(createdMember);
            for (Formula formula : formulas) {
                members.add(formula.member());
                if (formula.than() != null) {
                    members.add(formula.than());
                }
            }
            return members;
        }

        /**
         * The key's value for a resource whose record holds {@code record}, each member's timestamp as ISO-8601, at
         * {@code now}: the whole units, rounded down, since the date of the one formula the record is for; null when
         * the record holds none of the dates a formula needs.
         */
        String value(Map<String, List<String>> record, Instant now) {
            Instant used = formulas.stream().filter(Formula::used).findFirst()
                    .map(formula -> instant(record, formula.member())).orElse(null);
            Instant created = instant(record, createdMember);
            for (Formula formula : formulas) {
                Instant from = instant(record, formula.member());
                if (from != null && applies(formula, used, created, instant(record, formula.than()))) {
                    return String.valueOf(Math.floorDiv(Duration.between(from, now).getSeconds(),
                            unit.getDuration().getSeconds()));
                }
            }
            return null;
        }

        private static boolean applies(Formula formula, Instant used, Instant created, Instant than) {
            if (formula.used()) {
                return used != null;
            }
            if (used != null || created == null || than == null) {
                return false;
            }
            return "before".equals(formula.created()) ? created.isBefore(than) : !created.isBefore(than);
        }

        private static Instant instant(Map<String, List<String>> record, String member) {
            List<String> values = member == null ? null : record.get(member);
            if (values == null || values.isEmpty()) {
                return null;
            }
            try {
                return Instant.parse(values.getFirst());
            } catch (DateTimeParseException ignored) {
                // A member the record holds no timestamp in gives the formula no date to count from.
                return null;
            }
        }
    }

    private record Table(Map<String, List<Elapsed>> byAction, Map<String, List<String>> recordedBy) {}

    private static final Table TABLE = table(RequestConditionKeys.section("elapsedKeys"));

    private ElapsedConditionKeys() {}

    private static Table table(JsonNode section) {
        Map<String, List<Elapsed>> byAction = new LinkedHashMap<>();
        Map<String, List<String>> recordedBy = new LinkedHashMap<>();
        for (Map.Entry<String, JsonNode> entry : section.properties()) {
            JsonNode spec = entry.getValue();
            if (!"down".equals(text(spec, "rounding"))) {
                throw new IllegalStateException("Malformed elapsed condition key: " + entry.getKey());
            }
            List<Formula> formulas = new ArrayList<>();
            for (JsonNode formula : spec.path("formulas")) {
                String created = formula.path("created").isString() ? JsonNodes.asText(formula.get("created")) : null;
                if (!formula.path("used").isBoolean() || !formula.path("used").asBoolean()
                        && !"before".equals(created) && !"on or after".equals(created)) {
                    throw new IllegalStateException("Malformed elapsed condition key formula: " + formula);
                }
                formulas.add(new Formula(text(formula, "member"), formula.path("used").asBoolean(), created,
                        formula.path("than").isString() ? JsonNodes.asText(formula.get("than")) : null));
            }
            ChronoUnit unit = ChronoUnit.valueOf(text(spec, "unit").toUpperCase(Locale.ROOT) + "S");
            Elapsed elapsed = new Elapsed(entry.getKey(), unit, text(spec, "created"), List.copyOf(formulas));
            spec.path("actions").forEach(action -> byAction.computeIfAbsent(JsonNodes.asText(action),
                    ignored -> new ArrayList<>()).add(elapsed));
            String namespace = entry.getKey().split(":", 2)[0];
            for (Map.Entry<String, JsonNode> operation : spec.path("recordedBy").properties()) {
                List<String> members = new ArrayList<>();
                operation.getValue().forEach(member -> members.add(JsonNodes.asText(member)));
                recordedBy.put(namespace + ":" + operation.getKey(), List.copyOf(members));
            }
        }
        byAction.replaceAll((action, keys) -> List.copyOf(keys));
        return new Table(Map.copyOf(byAction), Map.copyOf(recordedBy));
    }

    private static String text(JsonNode spec, String field) {
        if (!spec.path(field).isString()) {
            throw new IllegalStateException("Malformed elapsed condition key: " + spec);
        }
        return JsonNodes.asText(spec.get(field));
    }

    /** The keys {@code action} takes that hold the time since a date of its resource's record; empty when none. */
    static List<Elapsed> of(String action) {
        return TABLE.byAction().getOrDefault(action, List.of());
    }

    /**
     * The members of the result of {@code operation} ({@code kms:ReEncrypt}) naming each resource whose record holds a
     * successful use of it: its {@code KeyId} and {@code SourceKeyId}, the two keys ReEncrypt uses; empty for an
     * operation whose use no record holds.
     */
    public static List<String> recordedResources(String operation) {
        return TABLE.recordedBy().getOrDefault(operation, List.of());
    }
}
