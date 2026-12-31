package io.floci.aws.services.amplify;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.StarWildcard;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

/**
 * The {@code deploy-manifest.json} of a server-side rendered app: which of its files or server answers a path (Amplify
 * Hosting User Guide, "Using the Amplify Hosting deployment specification to configure build output").
 *
 * @param compute the server of the app, or empty for one of static files alone
 */
record AmplifyDeployManifest(List<Route> routes, Optional<Compute> compute) {

    static final String FILE = "deploy-manifest.json";
    static final String STATIC_FOLDER = "static/";
    static final String COMPUTE_FOLDER = "compute/default/";

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final int MAX_ROUTES = 25;
    private static final int MAX_COMPUTE_MEGABYTES = 220;
    /** What a Next.js build leaves, which AWS turns into a server by itself. */
    private static final String NEXT_OUTPUT = "required-server-files.json";
    private static final int MAX_PATH_LENGTH = 255;
    private static final String CATCH_ALL = "/*";
    private static final String DEFAULT = "default";
    private static final Set<String> RUNTIMES = Set.of("nodejs20.x", "nodejs22.x", "nodejs24.x");

    enum Kind {
        STATIC("Static"), COMPUTE("Compute"), IMAGE_OPTIMIZATION("ImageOptimization");

        private final String value;

        Kind(String value) {
            this.value = value;
        }

        private static Kind of(String value) {
            for (Kind kind : values()) {
                if (kind.value.equals(value)) {
                    return kind;
                }
            }
            throw invalid("has a target of the unknown kind " + value);
        }
    }

    /** Where a route leads. {@code cacheControl} is null when the target names none. */
    record Target(Kind kind, String cacheControl) {
    }

    /** {@code fallback} answers when {@code target} has nothing for the path, or is null. */
    record Route(String path, Target target, Target fallback) {
    }

    record Compute(String runtime, String entrypoint) {
    }

    /**
     * Reads {@code content}.
     *
     * @throws IllegalArgumentException when it breaks a rule of the specification, with the reason
     */
    static AmplifyDeployManifest parse(String content) {
        JsonNode root;
        try {
            root = MAPPER.readTree(content);
        } catch (JacksonException e) {
            throw new IllegalArgumentException("The " + FILE + " is not valid JSON: " + e.getOriginalMessage(), e);
        }
        if (!root.path("version").isNumber() || root.path("version").doubleValue() != 1) {
            throw invalid("must have the version 1");
        }
        if (text(root.path("framework"), "name").isEmpty() || text(root.path("framework"), "version").isEmpty()) {
            throw invalid("must name its framework and the framework's version");
        }
        List<Route> routes = new ArrayList<>();
        for (JsonNode route : root.path("routes")) {
            routes.add(route(route));
        }
        if (routes.size() > MAX_ROUTES) {
            throw invalid("has more than " + MAX_ROUTES + " routes");
        }
        if (routes.isEmpty() || !CATCH_ALL.equals(routes.getLast().path())) {
            throw invalid("does not end its routes with one for " + CATCH_ALL);
        }
        AmplifyDeployManifest manifest = new AmplifyDeployManifest(List.copyOf(routes), compute(root));
        if (manifest.leadsTo(Kind.COMPUTE) && manifest.compute().isEmpty()) {
            throw invalid("has a Compute route, but no compute resource " + DEFAULT);
        }
        if (manifest.compute().isPresent() && !manifest.leadsTo(Kind.COMPUTE)) {
            throw invalid("has a compute resource, but no Compute route");
        }
        if (manifest.leadsTo(Kind.IMAGE_OPTIMIZATION)
                && (!manifest.leadsTo(Kind.COMPUTE) || !root.path("imageSettings").isObject())) {
            throw invalid("has an ImageOptimization route, which needs a Compute route and imageSettings");
        }
        return manifest;
    }

    /**
     * The manifest of the files in {@code site}, or empty when they have none.
     *
     * @throws IllegalArgumentException when it is invalid, or names files that are not there
     */
    static Optional<AmplifyDeployManifest> of(Path site) throws IOException {
        Path file = site.resolve(FILE);
        if (!Files.isRegularFile(file)) {
            if (Files.exists(site.resolve(NEXT_OUTPUT))) {
                throw new IllegalArgumentException("The build output is that of Next.js, which Floci serves only with "
                        + "a " + FILE + ".");
            }
            return Optional.empty();
        }
        AmplifyDeployManifest manifest = parse(Files.readString(file));
        if (manifest.leadsTo(Kind.STATIC) && !Files.isDirectory(site.resolve(STATIC_FOLDER))) {
            throw invalid("has a Static route, but there is no folder " + STATIC_FOLDER);
        }
        if (manifest.compute().isPresent()) {
            Path server = site.resolve(COMPUTE_FOLDER);
            Path entrypoint = AmplifySiteFiles.inside(server, manifest.compute().get().entrypoint());
            if (!Files.isRegularFile(entrypoint)) {
                throw invalid("names the entrypoint " + manifest.compute().get().entrypoint()
                        + ", which is not in the folder " + COMPUTE_FOLDER);
            }
            if (sizeOf(server) > MAX_COMPUTE_MEGABYTES * 1024L * 1024) {
                throw invalid("has a compute resource that is larger than " + MAX_COMPUTE_MEGABYTES + " MB");
            }
        }
        return Optional.of(manifest);
    }

    private static long sizeOf(Path folder) throws IOException {
        long size = 0;
        try (Stream<Path> files = Files.walk(folder)) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                size += Files.size(file);
            }
        }
        return size;
    }

    /** The first route that matches {@code path}, which the one for every path makes sure of. */
    Route routeOf(String path) {
        return routes.stream().filter(route -> StarWildcard.matches(route.path(), path)).findFirst().orElseThrow();
    }

    private boolean leadsTo(Kind kind) {
        return routes.stream().anyMatch(route -> route.target().kind() == kind
                || route.fallback() != null && route.fallback().kind() == kind);
    }

    private static Route route(JsonNode node) {
        String path = text(node, "path");
        if (!path.startsWith("/") || path.length() > MAX_PATH_LENGTH) {
            throw invalid("has a route whose path does not start with / or is longer than " + MAX_PATH_LENGTH
                    + " characters");
        }
        Target target = target(node.path("target"));
        Target fallback = node.path("fallback").isObject() ? target(node.path("fallback")) : null;
        if (fallback != null && fallback.kind() == target.kind()) {
            throw invalid("has a route for " + path + " that falls back to its own kind of target");
        }
        return new Route(path, target, fallback);
    }

    private static Target target(JsonNode node) {
        Kind kind = Kind.of(text(node, "kind"));
        if (kind == Kind.COMPUTE && !DEFAULT.equals(text(node, "src"))) {
            throw invalid("has a Compute target whose src is not " + DEFAULT);
        }
        String cacheControl = text(node, "cacheControl");
        return new Target(kind, kind == Kind.COMPUTE || cacheControl.isEmpty() ? null : cacheControl);
    }

    private static Optional<Compute> compute(JsonNode root) {
        Optional<Compute> compute = Optional.empty();
        for (JsonNode resource : root.path("computeResources")) {
            if (!DEFAULT.equals(text(resource, "name"))) {
                throw invalid("has a compute resource that is not named " + DEFAULT);
            }
            String runtime = text(resource, "runtime");
            if (!RUNTIMES.contains(runtime)) {
                throw invalid("has a compute resource with the unsupported runtime " + runtime);
            }
            if (text(resource, "entrypoint").isEmpty()) {
                throw invalid("has a compute resource without an entrypoint");
            }
            if (compute.isPresent()) {
                throw invalid("has more than one compute resource " + DEFAULT);
            }
            compute = Optional.of(new Compute(runtime, text(resource, "entrypoint")));
        }
        return compute;
    }

    private static String text(JsonNode node, String name) {
        return node.path(name).stringValue("");
    }

    private static IllegalArgumentException invalid(String reason) {
        return new IllegalArgumentException("The " + FILE + " " + reason + ".");
    }
}
