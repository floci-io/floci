package io.floci.aws.services.athena;

import io.floci.aws.core.common.JsonNodes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.PATCH;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.lang.annotation.Annotation;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Every operation {@link AthenaJsonHandler} serves has a route in {@link AthenaRestController}, the one
 * Athena's model gives it, so an operation added to the handler reaches the SDKs that send REST-JSON too.
 */
class AthenaRestRoutesInventoryTest {

    private static final String HANDLER = "src/main/java/io/floci/aws/services/athena/AthenaJsonHandler.java";
    private static final Pattern CASE = Pattern.compile("case \"([A-Z]\\w+)\" ->");
    private static final List<Class<? extends Annotation>> METHODS =
            List.of(GET.class, POST.class, PUT.class, PATCH.class, DELETE.class);

    @Test
    void everyServedOperationHasTheRouteTheModelGivesIt() throws IOException {
        Map<String, String> modeled = new TreeMap<>();
        JsonNode operations = modelOperations();
        Matcher served = CASE.matcher(Files.readString(Paths.get(HANDLER)));
        while (served.find()) {
            JsonNode route = operations.path(served.group(1));
            modeled.put(served.group(1), JsonNodes.asText(route.path("method")) + " " + JsonNodes.asText(route.path("requestUri")));
        }

        assertEquals(modeled, controllerRoutes());
    }

    private static JsonNode modelOperations() throws IOException {
        try (InputStream routes = Thread.currentThread().getContextClassLoader()
                .getResourceAsStream("aws/rest-routes.json")) {
            return new ObjectMapper().readTree(routes).path("models").path("athena").path("operations");
        }
    }

    /** The controller's routes by the operation each serves, which its method is named after. */
    private static Map<String, String> controllerRoutes() {
        Map<String, String> routes = new TreeMap<>();
        for (Method method : AthenaRestController.class.getDeclaredMethods()) {
            Path path = method.getAnnotation(Path.class);
            if (path == null || method.getName().startsWith("unserved")) {
                continue;
            }
            String operation = Character.toUpperCase(method.getName().charAt(0)) + method.getName().substring(1);
            routes.put(operation, httpMethod(method) + " " + path.value().replaceAll(":[^}]*}", "}"));
        }
        return routes;
    }

    private static String httpMethod(Method method) {
        return METHODS.stream().filter(method::isAnnotationPresent).findFirst().orElseThrow().getSimpleName();
    }
}
