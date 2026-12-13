package io.floci.aws.services.apigateway;

import java.util.ArrayList;
import java.util.List;

/** Reads the variables of a REST API resource path, which routing and the OpenAPI import share. */
final class ResourcePaths {

    private ResourcePaths() {
    }

    /** True for a path variable segment, {@code {name}} or a greedy {@code {name+}}. */
    static boolean isPathParameter(String segment) {
        return segment.startsWith("{") && segment.endsWith("}");
    }

    /**
     * True for a greedy path segment: {@code {proxy+}}, {@code {rest+}}, any {@code {name+}}.
     *
     * <p>AWS does not reserve the name: "you can use any string for the greedy path parameter
     * name", so the segment is recognised by its trailing {@code +} rather than by the
     * conventional {@code proxy} spelling. {@code {+}} is not greedy: the name must be present.
     */
    static boolean isGreedySegment(String segment) {
        return segment.length() > 3 && segment.startsWith("{") && segment.endsWith("+}");
    }

    /**
     * The variables of a resource path in order, a greedy {@code {proxy+}} as {@code proxy}. Routing fills a
     * greedy variable only where it ends the path, the one place AWS allows one, so a {@code {name+}}
     * part anywhere else names no variable; nor do a {@code {}} or {@code {+}} part, which neither
     * CreateResource nor the import refuses.
     *
     * @param resourcePath the resource's full path, such as {@code /items/{id}/{proxy+}}
     * @return the variable names, empty when the path has none
     */
    static List<String> variables(String resourcePath) {
        List<String> variables = new ArrayList<>();
        String[] segments = resourcePath.split("/");
        for (int i = 0; i < segments.length; i++) {
            String segment = segments[i];
            if (isGreedySegment(segment)) {
                if (i == segments.length - 1) {
                    variables.add(segment.substring(1, segment.length() - 2));
                }
            } else if (segment.length() > 2 && isPathParameter(segment) && !"{+}".equals(segment)) {
                variables.add(segment.substring(1, segment.length() - 1));
            }
        }
        return variables;
    }
}
