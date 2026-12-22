package io.floci.aws.services.bedrockruntime;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.DeadlineCharSequence;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/** Finds a guardrail's custom words and regexes in the text blocks of one request, for one source. */
final class GuardrailTextMatcher {

    private static final JsonNodeFactory JSON = JsonNodeFactory.instance;
    private static final String WORD_EDGE = "[\\p{L}\\p{M}\\p{N}_]";
    private static final String TIMEOUT = "A guardrail regex took too long to evaluate.";

    private final List<Rule> words = new ArrayList<>();
    private final List<Rule> regexes = new ArrayList<>();
    private final boolean full;
    private final long deadline;
    private final ArrayNode customWords = JSON.arrayNode();
    private final ArrayNode regexHits = JSON.arrayNode();
    private final Set<Rule> detected = new HashSet<>();
    private boolean blocked;
    private boolean anonymized;
    private boolean regexDetected;

    /** One word or regex, compiled once per request; {@code label} is the word or the regex's name. */
    private record Rule(String label, String regex, Pattern pattern, String action) {
    }

    private record Mask(int start, int end, String name) {
    }

    /**
     * {@code wordPolicy} and {@code sensitivePolicy} are the stored policies; {@code source} is INPUT or OUTPUT;
     * {@code full} also reports what no block contains; every regex match must end before {@code deadline}.
     */
    GuardrailTextMatcher(JsonNode wordPolicy, JsonNode sensitivePolicy, String source, boolean full, long deadline) {
        this.full = full;
        this.deadline = deadline;
        String prefix = "INPUT".equals(source) ? "input" : "output";
        for (JsonNode word : wordPolicy == null ? JSON.arrayNode() : wordPolicy.path("words")) {
            String text = word.path("text").stringValue(null);
            if (text != null && word.path(prefix + "Enabled").asBoolean(true)) {
                Pattern pattern = Pattern.compile("(?<!" + WORD_EDGE + ")" + Pattern.quote(text) + "(?!" + WORD_EDGE
                        + ")", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
                String action = "NONE".equals(word.path(prefix + "Action").stringValue("BLOCK")) ? "NONE" : "BLOCKED";
                words.add(new Rule(text, null, pattern, action));
            }
        }
        for (JsonNode regex : sensitivePolicy == null ? JSON.arrayNode() : sensitivePolicy.path("regexes")) {
            String name = regex.path("name").stringValue(null);
            String expression = regex.path("pattern").stringValue(null);
            if (name == null || expression == null || !regex.path(prefix + "Enabled").asBoolean(true)) {
                continue;
            }
            Pattern pattern;
            try {
                pattern = Pattern.compile(expression);
            } catch (PatternSyntaxException expected) {
                // CreateGuardrail refuses a malformed pattern, so a stored one never fails here.
                continue;
            }
            String action = switch (regex.path(prefix + "Action").stringValue(regex.path("action").stringValue("BLOCK"))) {
                case "ANONYMIZE" -> "ANONYMIZED";
                case "NONE" -> "NONE";
                default -> "BLOCKED";
            };
            regexes.add(new Rule(name, expression, pattern, action));
        }
    }

    /** Matches one text block and answers it with each anonymized match replaced by its regex's name. */
    String match(String text) {
        for (Rule word : words) {
            Matcher matcher = word.pattern().matcher(text);
            while (matcher.find()) {
                detect(word);
                customWords.addObject().put("match", matcher.group()).put("action", word.action())
                        .put("detected", true);
            }
        }
        List<Mask> masks = new ArrayList<>();
        for (Rule regex : regexes) {
            Matcher matcher = regex.pattern().matcher(new DeadlineCharSequence(text, deadline, TIMEOUT));
            while (find(matcher)) {
                if ("ANONYMIZED".equals(regex.action())) {
                    if (matcher.end() == matcher.start()) {
                        continue;
                    }
                    masks.add(new Mask(matcher.start(), matcher.end(), regex.label()));
                }
                detect(regex);
                regexDetected = true;
                regexHits.addObject().put("name", regex.label()).put("match", matcher.group())
                        .put("regex", regex.regex()).put("action", regex.action()).put("detected", true);
            }
        }
        anonymized |= !masks.isEmpty();
        return masked(text, masks);
    }

    private void detect(Rule rule) {
        detected.add(rule);
        blocked |= "BLOCKED".equals(rule.action());
    }

    /** A regex past the deadline, or deep enough to exhaust the stack, is a server error, never a pass. */
    private static boolean find(Matcher matcher) {
        try {
            return matcher.find();
        } catch (IllegalStateException | StackOverflowError e) {
            throw new AwsException("InternalServerException", TIMEOUT, 500);
        }
    }

    boolean blocked() {
        return blocked;
    }

    boolean anonymized() {
        return anonymized;
    }

    /** AWS bills a regex's free units only when one matched (guardrail-version-applies-word-and-regex-policies). */
    boolean regexDetected() {
        return regexDetected;
    }

    /** Overlapping matches are replaced together by the earliest one's name. */
    private static String masked(String text, List<Mask> masks) {
        masks.sort(Comparator.comparingInt(Mask::start));
        StringBuilder out = new StringBuilder();
        int at = 0;
        for (Mask mask : masks) {
            if (mask.start() < at) {
                at = Math.max(at, mask.end());
                continue;
            }
            out.append(text, at, mask.start()).append('{').append(mask.name()).append('}');
            at = mask.end();
        }
        return out.append(text.substring(at)).toString();
    }

    /** Adds what was found, and under {@code FULL} what no block contains, leaving out a policy with nothing. */
    void report(ObjectNode assessment) {
        if (full) {
            words.stream().filter(word -> !detected.contains(word)).forEach(word -> customWords.addObject()
                    .put("match", word.label()).put("action", "NONE").put("detected", false));
            regexes.stream().filter(regex -> !detected.contains(regex)).forEach(regex -> regexHits.addObject()
                    .put("name", regex.label()).put("regex", regex.regex()).put("action", "NONE")
                    .put("detected", false));
        }
        if (!customWords.isEmpty()) {
            ObjectNode wordPolicy = assessment.putObject("wordPolicy");
            wordPolicy.set("customWords", customWords);
        }
        if (!regexHits.isEmpty()) {
            ObjectNode sensitive = assessment.putObject("sensitiveInformationPolicy");
            sensitive.putArray("piiEntities");
            sensitive.set("regexes", regexHits);
        }
    }
}
