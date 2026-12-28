package io.floci.aws.services.amplifygen3;

import io.floci.aws.core.common.JacksonConfig;
import tools.jackson.core.JacksonException;
import tools.jackson.core.json.JsonReadFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectReader;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

/**
 * The {@code routes} and {@code spa_fallback} of an {@code amplify.jsonc}, for one environment (Amplify User Guide,
 * "Redirects and rewrites").
 */
record Gen3SiteRules(List<Route> routes, Optional<String> fallback) {

    static final String FILE = "amplify.jsonc";
    /** Floci's own limit, as every visit reads the file. */
    static final int MAX_BYTES = 1024 * 1024;
    static final Gen3SiteRules NONE = new Gen3SiteRules(List.of(), Optional.empty());

    private static final ObjectReader JSONC = JacksonConfig.jsonMapper().reader()
            .withFeatures(JsonReadFeature.ALLOW_JAVA_COMMENTS, JsonReadFeature.ALLOW_TRAILING_COMMA);
    private static final Set<Integer> STATUSES = Set.of(200, 301, 302, 307, 308);
    private static final Pattern WILDCARD = Pattern.compile("\\*|:[A-Za-z_][A-Za-z0-9_]*");
    private static final int MAX_FALLBACK = 1024;

    /** A redirect to {@code to}, or for the status 200 a rewrite. */
    record Route(Pattern path, int status, String to) {
    }

    /** @throws IllegalArgumentException for a file Amplify cannot apply, with the reason */
    static Gen3SiteRules parse(String text, String environmentName) {
        JsonNode config = read(text);
        // Those of an environment replace the others, also when there are none.
        JsonNode own = config.path("env").path(environmentName).path("routes");
        String at = own.isMissingNode() ? "routes" : "env." + environmentName + ".routes";
        List<Route> routes = new ArrayList<>();
        for (Map.Entry<String, JsonNode> route : (own.isMissingNode() ? config.path("routes") : own).properties()) {
            routes.add(route(at + "." + route.getKey(), route.getKey(), route.getValue()));
        }
        JsonNode fallback = config.path("spa_fallback");
        if (fallback.isMissingNode() || fallback.isNull()) {
            return new Gen3SiteRules(List.copyOf(routes), Optional.empty());
        }
        String page = fallback.stringValue("");
        if (!page.startsWith("/") || page.length() > MAX_FALLBACK) {
            throw new IllegalArgumentException("spa_fallback: must be a string that starts with / and has up to "
                    + MAX_FALLBACK + " characters");
        }
        return new Gen3SiteRules(List.copyOf(routes), Optional.of(page));
    }

    /** @throws IllegalArgumentException for a file that is not JSON with comments and trailing commas */
    static JsonNode read(String text) {
        try {
            return JSONC.readTree(text);
        } catch (JacksonException e) {
            throw new IllegalArgumentException(FILE + " is not valid JSONC: " + e.getOriginalMessage());
        }
    }

    private static Route route(String name, String pattern, JsonNode rule) {
        String to = rule.path("to").stringValue("");
        JsonNode stated = rule.path("status");
        int status = stated.isMissingNode() ? 200 : stated.intValue(0);
        if (to.isEmpty()) {
            throw new IllegalArgumentException(name + ": \"to\" is required"
                    + (stated.isMissingNode() ? "" : "; a status-only route is not supported"));
        }
        if (!STATUSES.contains(status)) {
            throw new IllegalArgumentException(name + ": \"status\" " + stated
                    + " is not supported; use 200, 301, 302, 307, or 308");
        }
        if (!pattern.startsWith("/")) {
            throw new IllegalArgumentException(name + ": a path pattern must start with /");
        }
        if (status == 200 && !to.startsWith("/")) {
            throw new IllegalArgumentException(name + ": a rewrite needs a path of the app in \"to\"");
        }
        return new Route(compiled(pattern), status, to);
    }

    private static Pattern compiled(String pattern) {
        return Pattern.compile(regexOf(pattern, WILDCARD, wildcard -> wildcard.equals("*") ? ".*" : "[^/]+"),
                Pattern.DOTALL);
    }

    /** The regular expression of a text with wildcards, each of which {@code meaning} gives one for. */
    static String regexOf(String text, Pattern wildcards, UnaryOperator<String> meaning) {
        StringBuilder regex = new StringBuilder();
        String[] parts = wildcards.splitWithDelimiters(text, 0);
        for (int i = 0; i < parts.length; i++) {
            regex.append(i % 2 == 0 ? Pattern.quote(parts[i]) : meaning.apply(parts[i]));
        }
        return regex.toString();
    }

    /** The first route that matches the whole path. */
    Optional<Route> routeOf(String path) {
        return routes.stream().filter(route -> route.path().matcher(path).matches()).findFirst();
    }
}
