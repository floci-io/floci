package io.floci.aws.services.appsync;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.FlociSidecarManager;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.ObjectMapper;

import java.util.Optional;

/** The GraphQL sidecar used by AppSync (issue #2917): the {@code floci/floci-sidecar-graphql} image. */
@ApplicationScoped
public class GraphqlSidecarManager extends FlociSidecarManager {
    static final String IMAGE_ENV = "FLOCI_SERVICES_APPSYNC_GRAPHQL_IMAGE";
    static final String URL_ENV = "FLOCI_SERVICES_APPSYNC_GRAPHQL_URL";
    static final Sidecar SIDECAR = new Sidecar("graphql", "GraphQL", 8181, IMAGE_ENV, URL_ENV);

    private final EmulatorConfig config;

    @Inject
    public GraphqlSidecarManager(ContainerBuilder containerBuilder,
                                 ContainerLifecycleManager lifecycleManager,
                                 EmulatorConfig config,
                                 ObjectMapper objectMapper) {
        super(SIDECAR, containerBuilder, lifecycleManager, config, objectMapper);
        this.config = config;
    }

    @Override
    protected String image() {
        return config.services().appsync().graphqlImage();
    }

    @Override
    protected Optional<String> configuredUrl() {
        return config.services().appsync().graphqlUrl();
    }

    @Override
    protected ContainerBuilder.Builder customize(ContainerBuilder.Builder container) {
        // The sidecar calls Floci back for every field that has a resolver, so it needs a
        // route to the host even when the embedded DNS server is not the one answering.
        return container.withHostDockerInternalOnLinux();
    }
}
