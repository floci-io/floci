package io.floci.aws.services.appsync;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.FlociSidecarManager;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** What AppSync gives the shared manager; the manager itself is FlociSidecarManagerTest's. */
class GraphqlSidecarManagerTest {

    private final EmulatorConfig.AppSyncServiceConfig appSync = mock(EmulatorConfig.AppSyncServiceConfig.class);
    private final GraphqlSidecarManager manager = new GraphqlSidecarManager(mock(ContainerBuilder.class),
            mock(ContainerLifecycleManager.class), config(appSync), JacksonConfig.jsonMapper());

    @Test
    void theGraphqlImageAndUrlComeFromAppSyncSettings() {
        when(appSync.graphqlImage()).thenReturn("floci/floci-sidecar-graphql:0.2.1");
        when(appSync.graphqlUrl()).thenReturn(Optional.of("http://graphql.internal:8181"));

        assertEquals("floci/floci-sidecar-graphql:0.2.1", manager.image());
        assertEquals(Optional.of("http://graphql.internal:8181"), manager.configuredUrl());
        assertEquals(new FlociSidecarManager.Sidecar("graphql", "GraphQL", 8181,
                "FLOCI_SERVICES_APPSYNC_GRAPHQL_IMAGE", "FLOCI_SERVICES_APPSYNC_GRAPHQL_URL"),
                GraphqlSidecarManager.SIDECAR);
    }

    @Test
    void theContainerGetsARouteToTheHostForTheSidecarsResolverCallbacks() {
        ContainerBuilder.Builder container = mock(ContainerBuilder.Builder.class, RETURNS_SELF);

        manager.customize(container);

        verify(container).withHostDockerInternalOnLinux();
    }

    private static EmulatorConfig config(EmulatorConfig.AppSyncServiceConfig appSync) {
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        when(config.services()).thenReturn(services);
        when(services.appsync()).thenReturn(appSync);
        return config;
    }
}
