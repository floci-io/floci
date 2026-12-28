package io.floci.aws.services.iam;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AbstractTagsController;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.ResolvedServiceCatalog;
import jakarta.ws.rs.HttpMethod;
import jakarta.ws.rs.core.MultivaluedHashMap;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.InputStream;
import java.lang.annotation.Annotation;
import java.lang.reflect.Method;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;

/**
 * A controller serving a route of an AWS model is listed by the service's descriptor, which is how IAM enforcement
 * reads an unsigned request, or one signed for another service, as that service's: a controller in none was served
 * without a credential. The routes of a service that takes any path, as S3 and MediaStore's data plane do, tell
 * nothing here.
 */
class RestControllerCatalogTest {

    private static final String PACKAGE = "io.floci.aws.";

    private final ResolvedServiceCatalog catalog =
            new ResolvedServiceCatalog(mock(EmulatorConfig.class, RETURNS_DEEP_STUBS));

    @Test
    void everyControllerServingAModeledRouteIsListedByAService() throws Exception {
        Set<String> scopes = scopes();
        List<Class<?>> controllers = controllers();
        List<String> unlisted = new ArrayList<>();
        int modeled = 0;
        for (Class<?> controller : controllers) {
            // A shared tagging controller's request is the service's its ARN names.
            if (AbstractTagsController.class.isAssignableFrom(controller)) {
                continue;
            }
            for (Method method : controller.getDeclaredMethods()) {
                String route = modeledRoute(scopes, controller, method);
                if (route == null) {
                    continue;
                }
                modeled++;
                if (catalog.servicesOf(controller).isEmpty()) {
                    unlisted.add(controller.getSimpleName() + "." + method.getName() + " serves " + route);
                }
            }
        }

        assertTrue(modeled > 1000, "the scan found only " + modeled + " modeled routes");
        assertEquals(List.of(), unlisted, "list these controllers in their service's descriptor");
    }

    /** The modeled route the resource method serves, under the scope it is authorized under; null for none. */
    private static String modeledRoute(Set<String> scopes, Class<?> controller, Method method) {
        String httpMethod = null;
        for (Annotation annotation : method.getAnnotations()) {
            HttpMethod verb = annotation.annotationType().getAnnotation(HttpMethod.class);
            httpMethod = verb == null ? httpMethod : verb.value();
        }
        if (httpMethod == null) {
            return null;
        }
        String path = modelPath(template(controller.getAnnotation(jakarta.ws.rs.Path.class))
                + template(method.getAnnotation(jakarta.ws.rs.Path.class)));
        for (String scope : scopes) {
            if (IamRestRoutes.vendored().takesRoute(scope, httpMethod, path, new MultivaluedHashMap<>())) {
                return httpMethod + " " + path + " of " + scope;
            }
        }
        return null;
    }

    // jakarta.ws.rs.Path clashes with the java.nio.file.Path the scan walks.
    private static String template(jakarta.ws.rs.Path path) {
        return path == null ? "" : "/" + path.value();
    }

    /** A request path of the template, each label given a value, without the internal prefix a filter moves it under. */
    private static String modelPath(String template) {
        StringBuilder path = new StringBuilder();
        int depth = 0;
        for (char c : template.toCharArray()) {
            if (c == '{' && depth++ == 0) {
                path.append("label");
            } else if (c == '}') {
                depth--;
            } else if (c != '{' && depth == 0) {
                path.append(c);
            }
        }
        return path.toString().replaceAll("/+", "/").replaceFirst("^/_[^/]+(?=/)", "");
    }

    private static Set<String> scopes() throws IOException {
        Set<String> scopes = new TreeSet<>();
        try (InputStream in = IamRestRoutes.class.getClassLoader().getResourceAsStream(IamRestRoutes.RESOURCE_NAME)) {
            JsonNode models = JacksonConfig.jsonMapper().readTree(in).path("models");
            models.forEach(model -> scopes.add(
                    IamAuthorizedActions.namespaceOf(model.path("credentialScope").asString(""))));
        }
        scopes.removeIf(scope -> IamRestRoutes.vendored().takesRoute(scope, HttpMethod.GET, "/any/path/at/all",
                new MultivaluedHashMap<>()));
        return scopes;
    }

    private static List<Class<?>> controllers() throws IOException, URISyntaxException {
        Path classes = Path.of(IamRestRoutes.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        List<Class<?>> controllers = new ArrayList<>();
        try (Stream<Path> files = Files.walk(classes)) {
            for (Path file : files.filter(file -> file.toString().endsWith(".class")).toList()) {
                StringBuilder name = new StringBuilder();
                classes.relativize(file).forEach(part -> name.append(name.isEmpty() ? "" : ".").append(part));
                name.setLength(name.length() - ".class".length());
                if (!name.toString().startsWith(PACKAGE) || name.indexOf("$") >= 0) {
                    continue;
                }
                Class<?> type = loaded(name.toString());
                if (type.isAnnotationPresent(jakarta.ws.rs.Path.class)) {
                    controllers.add(type);
                }
            }
        }
        return controllers;
    }

    private static Class<?> loaded(String name) {
        try {
            return Class.forName(name, false, RestControllerCatalogTest.class.getClassLoader());
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException("the scan found " + name + " but cannot load it", e);
        }
    }
}
