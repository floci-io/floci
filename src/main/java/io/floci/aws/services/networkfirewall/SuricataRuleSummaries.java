package io.floci.aws.services.networkfirewall;

import io.floci.aws.core.common.JsonNodes;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Reads what {@code DescribeRuleGroupSummary} says of each Suricata rule: its sid, msg and metadata. */
final class SuricataRuleSummaries {

    /** The member of a rule summary each rule option fills, by its keyword. */
    private static final Map<String, String> MEMBERS = Map.of("sid", "SID", "msg", "Msg", "metadata", "Metadata");
    private static final Pattern CONTINUED_LINE = Pattern.compile("\\\\\\R");

    private SuricataRuleSummaries() {
    }

    /**
     * Adds to {@code summaries} one entry for each rule of a rule group.
     *
     * @param rules the rules in Suricata's format, or null when the group has structured rules
     * @param statefulRules the group's {@code StatefulRules}, read when {@code rules} is null
     * @param options the {@code RuleOptions} to return, which are {@code SID}, {@code MSG} and {@code METADATA}
     */
    static void add(ArrayNode summaries, String rules, JsonNode statefulRules, Set<String> options) {
        if (rules != null) {
            for (String line : CONTINUED_LINE.matcher(rules).replaceAll(" ").split("\\R")) {
                String rule = line.strip();
                int open = rule.indexOf('(');
                if (!rule.startsWith("#") && open >= 0 && rule.endsWith(")")) {
                    put(summaries, optionsOf(rule.substring(open + 1, rule.length() - 1)), options);
                }
            }
            return;
        }
        for (JsonNode rule : statefulRules) {
            Map<String, String> read = new LinkedHashMap<>();
            for (JsonNode option : rule.path("RuleOptions")) {
                List<String> settings = new ArrayList<>();
                option.path("Settings").forEach(setting -> settings.add(JsonNodes.asText(setting)));
                read.put(JsonNodes.asText(option.path("Keyword")), unquoted(String.join(", ", settings)));
            }
            put(summaries, read, options);
        }
    }

    private static void put(ArrayNode summaries, Map<String, String> read, Set<String> options) {
        ObjectNode summary = summaries.addObject();
        MEMBERS.forEach((keyword, member) -> {
            if (options.contains(keyword.toUpperCase(Locale.ROOT)) && read.containsKey(keyword)) {
                summary.put(member, read.get(keyword));
            }
        });
    }

    /** The options of a rule's body by keyword. A semicolon inside quotes, or after a backslash, ends no option. */
    private static Map<String, String> optionsOf(String body) {
        Map<String, String> options = new LinkedHashMap<>();
        StringBuilder option = new StringBuilder();
        boolean quoted = false;
        for (int index = 0; index < body.length(); index++) {
            char current = body.charAt(index);
            if (current == '\\' && index + 1 < body.length()) {
                option.append(current).append(body.charAt(++index));
            } else if (current == ';' && !quoted) {
                putOption(options, option.toString());
                option.setLength(0);
            } else {
                quoted ^= current == '"';
                option.append(current);
            }
        }
        putOption(options, option.toString());
        return options;
    }

    private static void putOption(Map<String, String> options, String option) {
        int colon = option.indexOf(':');
        if (colon > 0) {
            options.put(option.substring(0, colon).strip(), unquoted(option.substring(colon + 1).strip()));
        }
    }

    private static String unquoted(String value) {
        boolean quoted = value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"");
        return quoted ? value.substring(1, value.length() - 1) : value;
    }
}
