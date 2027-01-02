package io.floci.aws.services.amplifygen3;

import io.floci.aws.core.common.JacksonConfig;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import java.util.stream.Stream;

/**
 * The {@code deployment-manifest.json} an adapter describes a site with a server by: which files are served, which
 * servers run, and what answers a request. It is read and applied as by the emulator AWS publishes with its adapters
 * ({@code @aws-amplifygen3/deployment-manifest}).
 *
 * @param files      the folder of the files that are served, empty for none
 * @param middleware the server that sees a request first
 * @param images     the addresses a site takes images of others from
 */
record Gen3Manifest(List<Route> routes, Map<String, Server> servers, String files, Optional<Middleware> middleware,
                    List<ImageSource> images) {

    static final String FILE = "deployment-manifest.json";
    /** Floci's own limit, as every visit reads the file. */
    static final int MAX_BYTES = 10 * 1024 * 1024;
    // Amplify User Guide, "Service quotas".
    private static final long MAX_SERVER_BYTES = 512L * 1024 * 1024;
    private static final String RUNTIME = "NodeJs-24.x";
    private static final Pattern STARS = Pattern.compile("\\*\\*?");
    private static final Pattern CAPTURE = Pattern.compile("\\$(\\d+)");
    private static final Set<String> KINDS = Set.of("static", "rewrite", "compute", "redirect", "imageOptimization",
            "headers");

    /** @param folder where its files are, relative to the manifest */
    record Server(String folder, String entrypoint) {
    }

    /** Which images of another host a site may show. What is null is not looked at. */
    record ImageSource(String protocol, Pattern host, String port, Pattern path) {

        private boolean has(URI image) {
            return (protocol == null || protocol.equals(image.getScheme()))
                    && (port == null || port.equals(image.getPort() < 0 ? "" : String.valueOf(image.getPort())))
                    && host.matcher(image.getHost()).matches()
                    && (path == null || path.matcher(image.getPath()).matches());
        }
    }

    /** @param withBody whether the server is sent the body of a request too */
    record Middleware(String server, List<Match> matches, boolean withBody) {

        boolean sees(Visit visit) {
            return matches.stream().anyMatch(match -> match.source().matcher(visit.path()).find()
                    && match.has().stream().allMatch(condition -> condition.holds(visit))
                    && match.missing().stream().noneMatch(condition -> condition.holds(visit)));
        }
    }

    record Match(Pattern source, List<Condition> has, List<Condition> missing) {
    }

    /** Holds when for each pair of patterns one header, or one parameter, has a matching name and value. */
    record Condition(Map<Pattern, Pattern> headers, Map<Pattern, Pattern> parameters) {

        private boolean holds(Visit visit) {
            return holds(headers, visit.headers()) && holds(parameters, visit.parameters());
        }

        private static boolean holds(Map<Pattern, Pattern> patterns, List<Map.Entry<String, String>> entries) {
            return patterns.entrySet().stream().allMatch(pattern -> entries.stream().anyMatch(entry ->
                    pattern.getKey().matcher(entry.getKey()).find()
                            && pattern.getValue().matcher(entry.getValue()).find()));
        }
    }

    /**
     * A request, as the routes see it.
     *
     * @param path       as it was sent
     * @param headers    with names in lower case
     * @param parameters those of the query, decoded
     */
    record Visit(String method, String path, List<Map.Entry<String, String>> headers,
                 List<Map.Entry<String, String>> parameters) {
    }

    /** @param methods empty for every method, and {@code status} is null when the route sets none */
    record Route(Pattern source, Set<String> methods, Optional<Target> target, JsonNode condition, Integer status,
                 Map<String, String> headers, Optional<Target> fallback) {
    }

    /**
     * What answers a request. Which of the others are not null depends on {@code kind}.
     *
     * @param uri a path or an address, which may have captures of the route's {@code source} as {@code $1}
     */
    record Target(String kind, String server, String uri, Integer status, String cacheControl) {
    }

    /**
     * What a request is answered with.
     *
     * @param target   with the captures in its {@code uri}, or null when only headers matched, which is a 404
     * @param fallback what answers when {@code target} has no such file, with the captures in its {@code uri} too
     * @param status   the status of the answer, or null for its own
     */
    record Answer(Target target, Optional<Target> fallback, Integer status, Map<String, String> headers) {
    }

    // --------------------------------------------------------------- reading

    /** @throws IllegalArgumentException for a manifest that cannot be applied, with the reason */
    static Gen3Manifest parse(String text) {
        JsonNode manifest;
        try {
            manifest = JacksonConfig.jsonMapper().readTree(text);
        } catch (JacksonException e) {
            throw invalid("is not valid JSON: " + e.getOriginalMessage());
        }
        if (!manifest.path("version").isInt() || !manifest.path("routes").isArray()
                || !manifest.path("compute").isObject() || !manifest.path("staticAssets").isString()) {
            throw invalid("needs a version, routes, compute and staticAssets");
        }
        Map<String, Server> servers = new LinkedHashMap<>();
        for (Map.Entry<String, JsonNode> compute : manifest.get("compute").properties()) {
            servers.put(compute.getKey(), server("compute." + compute.getKey(), compute.getValue()));
        }
        List<Route> routes = new ArrayList<>();
        for (JsonNode route : manifest.get("routes")) {
            routes.add(route("routes[" + routes.size() + "]", route, servers.keySet()));
        }
        JsonNode first = manifest.path("middleware").path("preCache");
        return new Gen3Manifest(List.copyOf(routes), servers, folder("staticAssets",
                manifest.get("staticAssets").stringValue()), first.isObject()
                ? Optional.of(middleware(first, servers.keySet())) : Optional.empty(),
                images(manifest.path("imageSettings")));
    }

    private static List<ImageSource> images(JsonNode settings) {
        List<ImageSource> images = new ArrayList<>();
        settings.path("domains").forEach(domain -> images.add(new ImageSource(null,
                Pattern.compile(Pattern.quote(domain.stringValue(""))), null, null)));
        settings.path("remotePatterns").forEach(remote -> {
            String path = remote.path("pathname").stringValue("");
            images.add(new ImageSource(remote.path("protocol").stringValue(null),
                    glob(remote.path("hostname").stringValue("")), remote.path("port").stringValue(null),
                    path.isEmpty() ? null : glob(path)));
        });
        return images;
    }

    /** A pattern where {@code **} is anything, and {@code *} anything within one label or segment. */
    private static Pattern glob(String text) {
        return Pattern.compile(Gen3SiteRules.regexOf(text, STARS, star -> star.equals("*") ? "[^./]*" : ".*"));
    }

    /** Whether the site may show the image at this address of another host. */
    boolean showsImage(String address) {
        try {
            URI image = new URI(address);
            return image.getHost() != null && images.stream().anyMatch(source -> source.has(image));
        } catch (URISyntaxException e) {
            return false;
        }
    }

    /** Checks the manifest of a site before it is stored, if the site has one. */
    static void check(Path site) throws IOException {
        Path file = site.resolve(FILE);
        if (!Files.exists(file)) {
            return;
        }
        if (Files.size(file) > MAX_BYTES) {
            throw invalid("is larger than 10 MB");
        }
        for (Map.Entry<String, Server> server : parse(Files.readString(file)).servers().entrySet()) {
            long bytes = 0;
            Path folder = site.resolve(server.getValue().folder()).normalize();
            Path entrypoint = folder.resolve(server.getValue().entrypoint()).normalize();
            if (!entrypoint.startsWith(folder) || !Files.isRegularFile(entrypoint)) {
                throw invalid("compute." + server.getKey() + " has no file " + server.getValue().entrypoint());
            }
            try (Stream<Path> paths = Files.walk(folder)) {
                for (Path path : paths.filter(Files::isRegularFile).toList()) {
                    bytes += Files.size(path);
                }
            }
            if (bytes > MAX_SERVER_BYTES) {
                throw invalid("compute." + server.getKey() + " is larger than 512 MB");
            }
        }
    }

    private static Server server(String at, JsonNode compute) {
        if (compute.has("arn")) {
            throw invalid(at + " is a function of your own, which Floci does not run");
        }
        String entrypoint = compute.path("entrypoint").stringValue("");
        if (!RUNTIME.equals(compute.path("runtime").stringValue(null)) || entrypoint.isEmpty()
                || compute.path("directory").stringValue("").isEmpty()) {
            throw invalid(at + " needs the runtime " + RUNTIME + ", a directory and an entrypoint");
        }
        return new Server(folder(at + ".directory", compute.get("directory").stringValue()), entrypoint);
    }

    /** A folder as the start of the keys of its files: without {@code ./}, and with a slash at the end. */
    private static String folder(String at, String path) {
        List<String> names = new ArrayList<>();
        for (String name : path.split("/")) {
            if (name.equals("..")) {
                throw invalid(at + " leads out of the output folder");
            }
            if (!name.isEmpty() && !name.equals(".")) {
                names.add(name);
            }
        }
        return names.isEmpty() ? "" : String.join("/", names) + "/";
    }

    private static Middleware middleware(JsonNode node, Set<String> servers) {
        String at = "middleware.preCache";
        List<Match> matches = new ArrayList<>();
        for (JsonNode match : node.path("matcher")) {
            matches.add(new Match(pattern(at, source(at + ".matcher[" + matches.size() + "]", match)),
                    conditions(at, match.path("has"), false), conditions(at, match.path("missing"), true)));
        }
        return new Middleware(named(at, node.path("computeName").stringValue(null), servers), matches,
                node.path("includeBody").booleanValue(false));
    }

    /** @param split makes a condition of each pair, as any one of those that must be missing rules a request out */
    private static List<Condition> conditions(String at, JsonNode nodes, boolean split) {
        List<Condition> conditions = new ArrayList<>();
        for (JsonNode node : nodes) {
            Map<Pattern, Pattern> headers = patterns(at, node.path("headers"));
            Map<Pattern, Pattern> parameters = patterns(at, node.path("query"));
            if (split) {
                headers.forEach((name, value) -> conditions.add(new Condition(Map.of(name, value), Map.of())));
                parameters.forEach((name, value) -> conditions.add(new Condition(Map.of(), Map.of(name, value))));
            } else {
                conditions.add(new Condition(headers, parameters));
            }
        }
        return conditions;
    }

    private static Map<Pattern, Pattern> patterns(String at, JsonNode node) {
        Map<Pattern, Pattern> patterns = new LinkedHashMap<>();
        node.properties().forEach(entry -> patterns.put(pattern(at, entry.getKey()),
                pattern(at, entry.getValue().stringValue(""))));
        return patterns;
    }

    private static Route route(String at, JsonNode route, Set<String> servers) {
        Set<String> methods = new HashSet<>();
        route.path("methods").forEach(method -> methods.add(method.stringValue("")));
        Map<String, String> headers = new LinkedHashMap<>();
        route.path("headers").properties().forEach(header ->
                headers.put(header.getKey(), header.getValue().stringValue("")));
        return new Route(pattern(at, source(at, route)), methods,
                target(at + ".target", route.path("target"), servers), route.path("condition"),
                route.path("statusCode").isInt() ? Integer.valueOf(route.get("statusCode").intValue()) : null, headers,
                target(at + ".fallback", route.path("fallback"), servers));
    }

    private static Optional<Target> target(String at, JsonNode target, Set<String> servers) {
        if (!target.isObject()) {
            return Optional.empty();
        }
        String kind = target.path("kind").stringValue("");
        if (!KINDS.contains(kind)) {
            throw invalid(at + " has the unknown kind \"" + kind + "\"");
        }
        String uri = target.path("targetUri").stringValue(null);
        boolean redirects = kind.equals("redirect");
        if (uri == null && (redirects || kind.equals("rewrite"))
                || redirects && !target.path("statusCode").isInt()) {
            throw invalid(at + " needs a targetUri" + (redirects ? " and a statusCode" : ""));
        }
        return Optional.of(new Target(kind, kind.equals("compute")
                ? named(at, target.path("computeName").stringValue(null), servers) : null, uri,
                redirects ? Integer.valueOf(target.get("statusCode").intValue()) : null,
                target.path("cacheControl").stringValue(null)));
    }

    private static String named(String at, String server, Set<String> servers) {
        if (server == null || !servers.contains(server)) {
            throw invalid(at + ": the computeName \"" + server + "\" does not exist in compute");
        }
        return server;
    }

    private static String source(String at, JsonNode node) {
        if (!node.path("source").isString()) {
            throw invalid(at + " needs a source");
        }
        return node.get("source").stringValue();
    }

    private static Pattern pattern(String at, String regex) {
        try {
            return Pattern.compile(regex);
        } catch (PatternSyntaxException e) {
            throw invalid(at + " has a pattern that cannot be used: " + e.getDescription());
        }
    }

    private static IllegalArgumentException invalid(String reason) {
        return new IllegalArgumentException(FILE + ": " + reason);
    }

    // --------------------------------------------------------------- routing

    /**
     * The answer of the first route that has one. A route of the kind {@code headers} only adds its headers to it, and
     * one whose condition does not hold is passed over, unless it has a fallback.
     */
    Optional<Answer> answer(Visit visit) {
        Map<String, String> added = new LinkedHashMap<>();
        for (Route route : routes) {
            Matcher source = route.source().matcher(visit.path());
            if (!source.find() || !route.methods().isEmpty() && !route.methods().contains(visit.method())) {
                continue;
            }
            boolean own = route.target().isPresent()
                    && (route.condition().isMissingNode() || holds(route.condition(), visit));
            Optional<Target> target = own ? route.target() : route.fallback();
            if (target.isEmpty()) {
                continue;
            }
            if (own) {
                added.putAll(route.headers());
            }
            if (target.get().kind().equals("headers")) {
                continue;
            }
            return Optional.of(new Answer(withCaptures(target.get(), source), own
                    ? route.fallback().map(fallback -> withCaptures(fallback, source)) : Optional.empty(),
                    route.status(), added));
        }
        return added.isEmpty() ? Optional.empty() : Optional.of(new Answer(null, Optional.empty(), 404, added));
    }

    private static Target withCaptures(Target target, Matcher source) {
        if (target.uri() == null) {
            return target;
        }
        String uri = CAPTURE.matcher(target.uri()).replaceAll(capture -> {
            // As written, for the whole match and for one the pattern does not have.
            int group = capture.group(1).length() > 4 ? 0 : Integer.parseInt(capture.group(1));
            if (group < 1 || group > source.groupCount()) {
                return Matcher.quoteReplacement(capture.group());
            }
            return Matcher.quoteReplacement(source.group(group) == null ? "" : source.group(group));
        });
        return new Target(target.kind(), target.server(), uri, target.status(), target.cacheControl());
    }

    private static boolean holds(JsonNode condition, Visit visit) {
        if (condition.has("and")) {
            return condition.get("and").valueStream().allMatch(part -> holds(part, visit));
        }
        if (condition.has("or")) {
            return condition.get("or").valueStream().anyMatch(part -> holds(part, visit));
        }
        String key = condition.path("key").stringValue("");
        String actual = switch (condition.path("operationType").stringValue("")) {
            case "Path" -> visit.path();
            case "Query" -> first(visit.parameters(), key);
            case "Header" -> first(visit.headers(), key.toLowerCase(Locale.ROOT));
            default -> null;
        };
        String expected = condition.path("value").stringValue("");
        return switch (condition.path("operation").stringValue("")) {
            case "Contains" -> actual != null && actual.contains(expected);
            case "StartsWith" -> actual != null && actual.startsWith(expected);
            case "EndsWith" -> actual != null && actual.endsWith(expected);
            case "Eq" -> expected.equals(actual);
            case "NotEq" -> !expected.equals(actual);
            case "Missing" -> actual == null;
            default -> false;
        };
    }

    private static String first(List<Map.Entry<String, String>> entries, String name) {
        return entries.stream().filter(entry -> entry.getKey().equals(name)).map(Map.Entry::getValue).findFirst()
                .orElse(null);
    }
}
