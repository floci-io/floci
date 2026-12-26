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
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.ToIntFunction;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import java.util.stream.Collectors;

/** Finds a guardrail's custom words, regexes and PII entities in one request's text, for one source. */
final class GuardrailTextMatcher {

    private static final JsonNodeFactory JSON = JsonNodeFactory.instance;
    private static final String WORD_EDGE = "[\\p{L}\\p{M}\\p{N}_]";
    private static final String LITERAL_EDGE = "[\\p{IsLatin}\\p{IsGreek}\\p{IsCyrillic}\\p{M}0-9_]";
    private static final String TIMEOUT = "A guardrail regex took too long to evaluate.";
    /** Floci's choice: the most matches of one classifier-found type reported in a text block. */
    private static final int MAX_LITERAL_MATCHES = 1_000;

    private final List<Rule> words = new ArrayList<>();
    private final List<Rule> regexes = new ArrayList<>();
    private final List<Rule> piiEntities = new ArrayList<>();
    private final boolean full;
    private final long deadline;
    private final ArrayNode customWords = JSON.arrayNode();
    private final ArrayNode regexHits = JSON.arrayNode();
    private final ArrayNode piiHits = JSON.arrayNode();
    private final Set<Rule> detected = new HashSet<>();
    private final Map<String, String> contextPii;
    private final Set<String> contextAsked = new LinkedHashSet<>();
    private boolean blocked;
    private boolean anonymized;
    private boolean regexDetected;
    private boolean piiApplies;
    private boolean piiSkipped;
    private boolean anyMatched;

    /**
     * One word, regex or PII entity, compiled once per request; {@code label} is the word, the regex's name or the
     * entity's type, {@code accepted} how much of a match counts, or -1 for none of it, and {@code literal} whether
     * it is a list of texts found by a classifier, which is capped and held to the deadline.
     */
    private record Rule(String label, String regex, Pattern pattern, String action, ToIntFunction<String> accepted,
            boolean literal) {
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
                words.add(new Rule(text, null, pattern, action, GuardrailPiiDetectors.WHOLE, false));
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
            regexes.add(new Rule(name, expression, pattern, action(regex, prefix), GuardrailPiiDetectors.WHOLE,
                    false));
        }
        addPiiEntities(sensitivePolicy, prefix);
        contextPii = contextPii(sensitivePolicy, source);
    }

    /** Adds each PII entity that applies to the source and has a detector, noting whether any applies. */
    private void addPiiEntities(JsonNode sensitivePolicy, String prefix) {
        for (JsonNode entity : sensitivePolicy == null ? JSON.arrayNode() : sensitivePolicy.path("piiEntities")) {
            String type = entity.path("type").stringValue(null);
            if (!evaluated(entity, type, prefix)) {
                continue;
            }
            piiApplies = true;
            GuardrailPiiDetectors.Detector detector = GuardrailPiiDetectors.of(type);
            if (detector != null) {
                piiEntities.add(new Rule(type, null, detector.pattern(), entityAction(entity, prefix),
                        detector.accepted(), false));
            }
        }
    }

    /**
     * An entity's action; one set to {@code NONE} only through {@code action} still blocks INPUT,
     * as recorded for EMAIL.
     */
    private static String entityAction(JsonNode entity, String prefix) {
        return onlyByAction(entity, prefix, "NONE") ? "BLOCKED" : action(entity, prefix);
    }

    /**
     * Adds {@code matches}, texts found by other means, as a PII entity of {@code type} with {@code action}
     * (BLOCKED, ANONYMIZED or NONE): they are found as written, never read as a pattern.
     */
    private void addLiteralPii(String type, String action, List<String> matches) {
        String alternatives = matches.stream().sorted(Comparator.comparingInt(String::length).reversed())
                .map(Pattern::quote).collect(Collectors.joining("|"));
        piiEntities.add(new Rule(type, null, literalPattern(alternatives), action, GuardrailPiiDetectors.WHOLE,
                true));
    }

    /**
     * A pattern for already quoted {@code alternatives} not preceded or followed by a Latin, Greek or Cyrillic
     * letter, a mark, an ASCII digit or {@code _}; scripts written without spaces, such as CJK, have no edge.
     */
    private static Pattern literalPattern(String alternatives) {
        return Pattern.compile("(?<!" + LITERAL_EDGE + ")(?:" + alternatives + ")(?!" + LITERAL_EDGE + ")");
    }

    /**
     * Takes the texts a classifier found for each context type of {@link #contextPii}: each occurrence is a match of
     * its type, and under {@code FULL} a type with none is reported with an empty match.
     */
    void addContextPii(Map<String, List<String>> found) {
        found.forEach((type, matches) -> {
            if (contextPii.containsKey(type)) {
                contextAsked.add(type);
                if (!matches.isEmpty()) {
                    addLiteralPii(type, contextPii.get(type), matches);
                }
            }
        });
    }

    private static boolean evaluated(JsonNode entity, String type, String prefix) {
        return type != null && entity.path(prefix + "Enabled").asBoolean(true)
                && !onlyByAction(entity, prefix, "ANONYMIZE");
    }

    /**
     * The PII types that need context, which a classifier can find, and apply to {@code source}, each with its action
     * (BLOCKED, ANONYMIZED or NONE).
     */
    static Map<String, String> contextPii(JsonNode sensitivePolicy, String source) {
        String prefix = "INPUT".equals(source) ? "input" : "output";
        Map<String, String> types = new LinkedHashMap<>();
        for (JsonNode entity : sensitivePolicy == null ? JSON.arrayNode() : sensitivePolicy.path("piiEntities")) {
            String type = entity.path("type").stringValue(null);
            if (evaluated(entity, type, prefix) && GuardrailPiiDetectors.definition(type) != null) {
                types.put(type, entityAction(entity, prefix));
            }
        }
        return types;
    }

    /** The assessment's action for a regex or PII entity, from its action for the source or else its {@code action}. */
    private static String action(JsonNode entry, String prefix) {
        return switch (entry.path(prefix + "Action").stringValue(entry.path("action").stringValue("BLOCK"))) {
            case "ANONYMIZE" -> "ANONYMIZED";
            case "NONE" -> "NONE";
            default -> "BLOCKED";
        };
    }

    /**
     * Whether, on INPUT, the entity sets no {@code inputAction} and its {@code action} is {@code value}: then
     * ANONYMIZE is not evaluated (apply-guardrail-pii-anonymize-masks-output) and NONE blocks, both recorded for EMAIL.
     */
    private static boolean onlyByAction(JsonNode entity, String prefix, String value) {
        return "input".equals(prefix) && entity.path("inputAction").stringValue(null) == null
                && value.equals(entity.path("action").stringValue(null));
    }

    /** Finds the custom words in every text block, before {@link #match}. */
    void matchWords(List<String> texts) {
        for (String text : texts) {
            for (Rule word : words) {
                Matcher matcher = word.pattern().matcher(text);
                while (matcher.find()) {
                    detect(word);
                    customWords.addObject().put("match", matcher.group()).put("action", word.action())
                            .put("detected", true);
                }
            }
        }
    }

    /**
     * Leaves PII entities unevaluated and unbilled, as AWS does for a request a denied topic or a custom word
     * already blocks; regexes are still evaluated.
     */
    void skipPii() {
        piiSkipped = true;
    }

    /**
     * Matches one text block's regexes and PII entities and answers it with each anonymized match replaced by its
     * name or type.
     */
    String match(String text) {
        anyMatched = true;
        List<Mask> masks = new ArrayList<>();
        CharSequence bounded = new DeadlineCharSequence(text, deadline, TIMEOUT);
        for (Rule regex : regexes) {
            scan(regex, bounded, masks, match -> {
                regexDetected = true;
                regexHits.addObject().put("name", regex.label()).put("match", match).put("regex", regex.regex())
                        .put("action", regex.action()).put("detected", true);
            });
        }
        for (Rule entity : piiSkipped ? List.<Rule>of() : piiEntities) {
            CharSequence subject = entity.literal() ? bounded : text;
            scan(entity, subject, masks, match -> piiHits.addObject().put("match", match).put("type", entity.label())
                    .put("action", entity.action()).put("detected", true));
        }
        anonymized |= !masks.isEmpty();
        return masked(text, masks);
    }

    /**
     * Reports each match of {@code rule} in {@code text}, adding a mask for each one it anonymizes. The search goes on
     * match after match, and right after the part {@code accepted} keeps only when it trims or rejects a candidate;
     * a literal rule goes on from the next character, so texts that overlap are all masked, and skips a match that
     * lies within one it found before.
     */
    private void scan(Rule rule, CharSequence text, List<Mask> masks, Consumer<String> report) {
        Matcher matcher = rule.pattern().matcher(text);
        boolean found = find(matcher, -1);
        int reported = 0;
        int covered = 0;
        while (found) {
            int start = matcher.start();
            int length = rule.accepted().applyAsInt(matcher.group());
            int end = start + Math.max(length, 0);
            boolean whole = start + length == matcher.end();
            boolean inside = rule.literal() && end <= covered;
            if (length >= 0 && !inside && !(end == start && "ANONYMIZED".equals(rule.action()))) {
                covered = end;
                if ("ANONYMIZED".equals(rule.action())) {
                    masks.add(new Mask(start, end, rule.label()));
                }
                detect(rule);
                if (!rule.literal() || reported < MAX_LITERAL_MATCHES) {
                    report.accept(text.subSequence(start, end).toString());
                    reported++;
                }
            }
            int from = rule.literal() ? start + 1 : Math.max(end, start + 1);
            found = whole && !rule.literal() ? find(matcher, -1) : from <= text.length() && find(matcher, from);
        }
    }

    private void detect(Rule rule) {
        detected.add(rule);
        blocked |= "BLOCKED".equals(rule.action());
    }

    /**
     * The next match after the last one, or the first from {@code from} when it is 0 or more. A regex past the
     * deadline, or deep enough to exhaust the stack, is a server error, never a pass.
     */
    private static boolean find(Matcher matcher, int from) {
        try {
            return from < 0 ? matcher.find() : matcher.find(from);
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

    /**
     * Whether PII units are billed: a PII entity applies to the source, matched or not, and no custom word or denied
     * topic already blocked the request.
     */
    boolean piiApplies() {
        return piiApplies && !piiSkipped;
    }

    /** AWS bills a regex's free units only when one matched (guardrail-version-applies-word-and-regex-policies). */
    boolean regexDetected() {
        return regexDetected;
    }

    /** Overlapping matches are replaced together by the earliest one's name, a regex's before an entity's. */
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
        if (full && !piiSkipped) {
            Set<String> found = new HashSet<>();
            piiHits.forEach(hit -> found.add(hit.path("type").stringValue()));
            piiEntities.stream().filter(entity -> anyMatched && !entity.literal() && !detected.contains(entity))
                    .forEach(entity -> piiHits.addObject().put("match", "").put("type", entity.label())
                            .put("action", "NONE").put("detected", false));
            contextAsked.stream().filter(type -> !found.contains(type)).forEach(type -> piiHits.addObject()
                    .put("match", "").put("type", type).put("action", "NONE").put("detected", false));
        }
        if (!customWords.isEmpty()) {
            ObjectNode wordPolicy = assessment.putObject("wordPolicy");
            wordPolicy.set("customWords", customWords);
        }
        if (!regexHits.isEmpty() || !piiHits.isEmpty()) {
            ObjectNode sensitive = assessment.putObject("sensitiveInformationPolicy");
            sensitive.set("piiEntities", piiHits);
            sensitive.set("regexes", regexHits);
        }
    }
}
