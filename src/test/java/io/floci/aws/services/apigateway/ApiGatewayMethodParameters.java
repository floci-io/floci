package io.floci.aws.services.apigateway;

import io.restassured.path.json.JsonPath;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The method request parameters a test's method declares. AWS refuses an integration mapping or cache key
 * whose {@code method.request.*} source the method does not declare, so a test that maps one declares it first.
 */
final class ApiGatewayMethodParameters {

    private ApiGatewayMethodParameters() {
    }

    /**
     * Each method request parameter the mapping sources read, declared optional. A multi-value source declares
     * its single-value parameter, the one AWS checks; a source that is not a method request parameter
     * (a context variable, a body, a static value) declares nothing.
     */
    static Map<String, Boolean> declaredParameters(Collection<?> mappingSources) {
        Map<String, Boolean> declared = new LinkedHashMap<>();
        for (Object source : mappingSources) {
            String parameter = String.valueOf(source)
                    .replaceFirst("^method\\.request\\.multivalue(header|querystring)\\.", "method.request.$1.");
            if (parameter.matches("method\\.request\\.(path|querystring|header)\\..+")) {
                declared.put(parameter, false);
            }
        }
        return declared;
    }

    /** A PutMethod body declaring the parameters the mapping sources read. */
    static Map<String, Object> methodDeclaring(String authorizationType, Collection<?> mappingSources) {
        return Map.of("authorizationType", authorizationType,
                "requestParameters", declaredParameters(mappingSources));
    }

    /** A PutMethod body declaring the parameters an integration's {@code requestParameters} JSON reads, if any. */
    static Map<String, Object> methodDeclaringSourcesOf(String authorizationType, String requestParametersJson) {
        return methodDeclaring(authorizationType, requestParametersJson == null ? List.of()
                : JsonPath.from(requestParametersJson).<String, String>getMap("$").values());
    }
}
