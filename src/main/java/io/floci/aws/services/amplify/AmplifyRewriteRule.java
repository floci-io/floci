package io.floci.aws.services.amplify;

import io.floci.aws.core.common.DeadlineCharSequence;
import io.floci.aws.core.common.HttpHeaderFields;
import io.floci.aws.services.amplify.model.CustomRule;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * A redirect or rewrite rule of an app, as the edge reads it (Amplify Hosting User Guide, "Setting up redirects and
 * rewrites"). A source is a path with {@code <placeholders>} for a segment each and a {@code <*>} that can only end it,
 * a regular expression between {@code </} and {@code />}, or a domain with no path.
 *
 * @param query the query parameters the source names, each with a value or a placeholder for one
 */
record AmplifyRewriteRule(Pattern path, List<String> placeholders, Map<String, String> query, String domain,
                          String target, String status) {

    static final String MOVED = "301";
    static final String FOUND = "302";
    static final String REWRITE = "200";
    static final String NOT_FOUND = "404";
    static final String NOT_FOUND_REWRITE = "404-200";

    private static final Logger LOG = Logger.getLogger(AmplifyRewriteRule.class);
    private static final String REST = "*";
    private static final long MATCH_NANOS = 100_000_000L;
    private static final Pattern PLACEHOLDER = Pattern.compile("<([^<>]+)>");
    private static final Pattern DOMAIN = Pattern.compile("https?://([^/?]+)(/.*)?");

    /** The rule {@code rule} states, or empty for one the edge ignores. */
    static Optional<AmplifyRewriteRule> of(CustomRule rule) {
        if (rule.condition() != null && !rule.condition().isBlank()) {
            // A country code, and Floci does not know a visitor's country.
            return Optional.empty();
        }
        if (!HttpHeaderFields.isValidValue(rule.target())) {
            return Optional.empty();
        }
        String source = rule.source();
        String status = rule.status() == null || rule.status().isEmpty() ? MOVED : rule.status();
        Matcher domain = DOMAIN.matcher(source);
        if (domain.matches()) {
            return domain.group(2) != null && domain.group(2).length() > 1 ? Optional.empty()
                    : Optional.of(new AmplifyRewriteRule(null, List.of(), Map.of(), domain.group(1), rule.target(),
                            status));
        }
        if (source.startsWith("</") && source.endsWith("/>")) {
            return regex(source.substring(2, source.length() - 2)).map(pattern ->
                    new AmplifyRewriteRule(pattern, List.of(), Map.of(), null, rule.target(), status));
        }
        int mark = source.indexOf('?');
        String path = mark < 0 ? source : source.substring(0, mark);
        List<String> names = new ArrayList<>();
        return pathPattern(path, names).map(pattern -> new AmplifyRewriteRule(pattern, List.copyOf(names),
                parameters(mark < 0 ? null : source.substring(mark + 1)), null, rule.target(), status));
    }

    /** Where the rule sends a request, or empty when it is not one of the rule's. */
    Optional<String> targetOf(String host, String rawPath, String rawQuery) {
        if (domain != null) {
            return domain.equalsIgnoreCase(host) ? Optional.of(joined(target, rawPath)) : Optional.empty();
        }
        Matcher matcher = path.matcher(new DeadlineCharSequence(rawPath, System.nanoTime() + MATCH_NANOS,
                "The rule took too long to match."));
        if (!found(matcher)) {
            return Optional.empty();
        }
        Map<String, String> values = new HashMap<>();
        for (int i = 0; i < placeholders.size(); i++) {
            values.put(placeholders.get(i), matcher.group(i + 1));
        }
        Map<String, String> sent = parameters(rawQuery);
        for (Map.Entry<String, String> wanted : query.entrySet()) {
            String value = sent.get(wanted.getKey());
            Matcher placeholder = PLACEHOLDER.matcher(wanted.getValue());
            if (value == null || !placeholder.matches() && !value.equals(wanted.getValue())) {
                return Optional.empty();
            }
            if (placeholder.matches()) {
                values.put(placeholder.group(1), value);
            }
        }
        return Optional.of(PLACEHOLDER.matcher(target).replaceAll(found ->
                Matcher.quoteReplacement(values.getOrDefault(found.group(1), found.group()))));
    }

    /** The expression is the app's and the path the visitor's, so the backtracking of the two is bounded. */
    private static boolean found(Matcher matcher) {
        try {
            return matcher.find();
        } catch (IllegalStateException e) {
            LOG.warnv("An Amplify rule is skipped, its expression {0} took too long to match", matcher.pattern());
            return false;
        }
    }

    /** The location of a redirect: {@code location} with the request's query, unless either address has its own. */
    String withQuery(String location, String rawQuery) {
        return rawQuery == null || rawQuery.isEmpty() || !query.isEmpty() || location.contains("?")
                ? location : location + "?" + rawQuery;
    }

    private static String joined(String target, String rawPath) {
        return target.endsWith("/") ? target + rawPath.substring(1) : target + rawPath;
    }

    private static Optional<Pattern> pathPattern(String path, List<String> names) {
        StringBuilder regex = new StringBuilder("\\A");
        Matcher placeholder = PLACEHOLDER.matcher(path);
        int from = 0;
        while (placeholder.find()) {
            boolean rest = REST.equals(placeholder.group(1));
            if (rest && placeholder.end() != path.length()) {
                return Optional.empty();
            }
            regex.append(Pattern.quote(path.substring(from, placeholder.start()))).append(rest ? "(.*)" : "([^/]+)");
            names.add(placeholder.group(1));
            from = placeholder.end();
        }
        return Optional.of(Pattern.compile(regex + Pattern.quote(path.substring(from)) + "\\z"));
    }

    private static Optional<Pattern> regex(String expression) {
        try {
            return Optional.of(Pattern.compile(expression));
        } catch (PatternSyntaxException e) {
            LOG.debugv("An Amplify rule is ignored for its regular expression {0}: {1}", expression, e.getMessage());
            return Optional.empty();
        }
    }

    private static Map<String, String> parameters(String rawQuery) {
        Map<String, String> parameters = new HashMap<>();
        if (rawQuery != null) {
            for (String parameter : rawQuery.split("&")) {
                int equals = parameter.indexOf('=');
                if (equals > 0) {
                    parameters.putIfAbsent(parameter.substring(0, equals), parameter.substring(equals + 1));
                }
            }
        }
        return parameters;
    }
}
