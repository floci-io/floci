package io.floci.aws.services.aps;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.VendoredResources;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The Prometheus-compatible APIs AMP serves on a workspace's {@code prometheusEndpoint}, read once
 * from the vendored {@code aws/aps-prometheus-apis.json}, which
 * tools/aws/regen_aps_prometheus_apis.py copies from the AMP user guide's "Prometheus-compatible
 * APIs" page and the page of each API it lists: each API's routes, a method and a path whose
 * placeholders each match one path segment. A missing or malformed resource is a build defect, so
 * loading fails with {@link IllegalStateException}.
 */
final class ApsPrometheusApis {

    static final String RESOURCE_NAME = "aws/aps-prometheus-apis.json";

    /** The start of every route's path. */
    private static final String PATH_START = "/workspaces/";
    private static final Pattern PLACEHOLDER = Pattern.compile("^\\{[A-Za-z][A-Za-z0-9-]*}$");
    /**
     * What a placeholder matches: one segment of unreserved characters, not {@code .} or {@code ..}.
     * The values the APIs take there, a workspace id, a label name (Prometheus escapes any other
     * character as {@code U__}) and a silence id, are all of that form, and a segment that is not,
     * an encoded slash or a dot segment, could resolve outside the API's path once Cortex decodes
     * and cleans it.
     */
    private static final String SEGMENT = "(?!\\.{1,2}(?:/|$))[A-Za-z0-9._~-]+";

    /** A route: the API it belongs to, the method, the path as the page gives it, and its matcher. */
    record Route(String api, String method, String path, Pattern pattern) {
    }

    private static final class Holder {
        static final ApsPrometheusApis TABLE = VendoredResources.read(RESOURCE_NAME,
                "AMP Prometheus-compatible API table", ApsPrometheusApis::parse);
    }

    private final List<Route> routes;

    private ApsPrometheusApis(List<Route> routes) {
        this.routes = List.copyOf(routes);
    }

    static ApsPrometheusApis table() {
        return Holder.TABLE;
    }

    static ApsPrometheusApis parse(InputStream in) throws IOException {
        JsonNode root = JacksonConfig.jsonMapper().readTree(in);
        List<Route> routes = new ArrayList<>();
        for (JsonNode api : root.path("apis")) {
            String name = JsonNodes.asText(api.path("name"), null);
            for (JsonNode route : api.path("routes")) {
                String method = JsonNodes.asText(route.path("method"), null);
                String path = JsonNodes.asText(route.path("path"), null);
                if (name == null || method == null || path == null || !path.startsWith(PATH_START)) {
                    throw new IllegalStateException(RESOURCE_NAME + " gives " + api + ", which is not an API with "
                            + "its routes");
                }
                routes.add(new Route(name, method, path, pattern(path)));
            }
        }
        if (routes.isEmpty()) {
            throw new IllegalStateException(RESOURCE_NAME + " lists no API");
        }
        return new ApsPrometheusApis(routes);
    }

    /** Every route, in the table's order. */
    List<Route> routes() {
        return routes;
    }

    /** Whether some API is served on the path, whatever the method. */
    boolean servesPath(String path) {
        // Requests of every service are asked here.
        return path.startsWith(PATH_START)
                && routes.stream().anyMatch(route -> route.pattern().matcher(path).matches());
    }

    /** The route served on the path for the method, if any. */
    Optional<Route> route(String method, String path) {
        return routes.stream()
                .filter(route -> route.method().equals(method) && route.pattern().matcher(path).matches())
                .findFirst();
    }

    /** The methods some API is served for on the path, in the table's order. */
    Set<String> methods(String path) {
        Set<String> methods = new LinkedHashSet<>();
        for (Route route : routes) {
            if (route.pattern().matcher(path).matches()) {
                methods.add(route.method());
            }
        }
        return methods;
    }

    /** The path's matcher: a literal segment matches itself, a placeholder one {@link #SEGMENT}. */
    private static Pattern pattern(String path) {
        StringBuilder regex = new StringBuilder("^");
        for (String segment : path.substring(1).split("/", -1)) {
            regex.append('/');
            regex.append(PLACEHOLDER.matcher(segment).matches() ? SEGMENT : Pattern.quote(segment));
        }
        return Pattern.compile(regex.append('$').toString());
    }
}
