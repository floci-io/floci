package io.floci.aws.services.cloudwatch.metrics;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The warnings and informational annotations a query's evaluation gives, as Prometheus's {@code util/annotations} keeps
 * and renders them: one for each message, the last place it was given at kept, each written {@code PromQL warning:
 * <message> (<line>:<column>)} or {@code PromQL info: ...} with the place of the expression it is about, and at most
 * 10 of each in a response, then how many more there were.
 */
final class PromQlAnnotations {

    /** The warnings, and the infos, a response carries at most, as Prometheus's API passes them. */
    static final int MAX_INFOS = 10;

    private final String query;
    private final Map<PromQlExpr, Integer> starts;
    private final Map<String, Integer> infos = new LinkedHashMap<>();
    private final Map<String, Integer> warnings = new LinkedHashMap<>();
    /** The scan whose budget each message kept is counted against, once the query has one. */
    private PromQlScan scan;

    PromQlAnnotations(String query, Map<PromQlExpr, Integer> starts) {
        this.query = query;
        this.starts = starts;
    }

    /** The annotations of a query nothing records the places of, as in a test's own evaluation. */
    static PromQlAnnotations none() {
        return new PromQlAnnotations("", new IdentityHashMap<>());
    }

    /** Counts each message kept from now on against {@code scan}'s budget, as the query holds it until it ends. */
    void chargeTo(PromQlScan scan) {
        this.scan = scan;
    }

    /** An informational annotation, {@code message} about the expression {@code at}. */
    void info(String message, PromQlExpr at) {
        add(infos, message, at);
    }

    /** A warning, {@code message} about the expression {@code at}. */
    void warning(String message, PromQlExpr at) {
        add(warnings, message, at);
    }

    private void add(Map<String, Integer> annotations, String message, PromQlExpr at) {
        // Prometheus keys an annotation by its message, so the same message again keeps only its last place.
        if (annotations.remove(message) == null && scan != null) {
            scan.hold(0, PromQlScan.ENTRY_BYTES + 2L * message.length());
        }
        annotations.put(message, starts.getOrDefault(at, -1));
    }

    /** The infos as a response gives them. */
    List<String> infos() {
        return rendered(infos, "PromQL info: ", " more info annotations omitted");
    }

    /** The warnings as a response gives them. */
    List<String> warnings() {
        return rendered(warnings, "PromQL warning: ", " more warning annotations omitted");
    }

    private List<String> rendered(Map<String, Integer> annotations, String prefix, String omitted) {
        List<String> rendered = new ArrayList<>();
        int skipped = 0;
        for (Map.Entry<String, Integer> annotation : annotations.entrySet()) {
            if (rendered.size() < MAX_INFOS) {
                rendered.add(prefix + annotation.getKey() + place(annotation.getValue()));
            } else {
                skipped++;
            }
        }
        if (skipped > 0) {
            rendered.add(skipped + omitted);
        }
        return rendered;
    }

    /** {@code " (<line>:<column>)"} of a place in the query, as Prometheus's {@code StartPosInput} writes it. */
    private String place(int start) {
        if (start < 0 || query.isEmpty() || start > query.length()) {
            return "";
        }
        int line = 1;
        int lastBreak = -1;
        for (int i = 0; i < start; i++) {
            if (query.charAt(i) == '\n') {
                line++;
                lastBreak = i;
            }
        }
        return " (" + line + ":" + (start - lastBreak) + ")";
    }
}
