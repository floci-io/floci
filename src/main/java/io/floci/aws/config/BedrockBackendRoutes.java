package io.floci.aws.config;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

public final class BedrockBackendRoutes {

    private BedrockBackendRoutes() {
    }

    public enum Backend {
        STUB, PROXY, CLI;

        public static Backend from(String value) {
            for (Backend backend : values()) {
                if (backend.name().equalsIgnoreCase(value)) {
                    return backend;
                }
            }
            return null;
        }
    }

    public record Route(String prefix, Backend backend) {
    }

    public static List<Route> validate(List<EmulatorConfig.BedrockBackendRouteConfig> routes) {
        if (routes == null || routes.isEmpty()) {
            return List.of();
        }
        List<Route> validated = new ArrayList<>();
        for (int i = 0; i < routes.size(); i++) {
            EmulatorConfig.BedrockBackendRouteConfig route = routes.get(i);
            String path = "floci.services.bedrock-runtime.backend-routes[" + i + "]";
            if (route == null) {
                throw new IllegalStateException(path + " must not be null");
            }
            String prefix = value(route.modelPrefix());
            if (prefix == null || prefix.isBlank()) {
                throw new IllegalStateException(path + ".model-prefix is required and must not be blank");
            }
            String name = value(route.backend());
            if (name == null || name.isBlank()) {
                throw new IllegalStateException(path + ".backend is required and must be stub, proxy, or cli");
            }
            Backend backend = Backend.from(name);
            if (backend == null) {
                throw new IllegalStateException(path + ".backend must be stub, proxy, or cli, not \"" + name + "\"");
            }
            validated.add(new Route(prefix, backend));
        }
        return List.copyOf(validated);
    }

    private static String value(Optional<String> value) {
        return value == null ? null : value.orElse(null);
    }
}
