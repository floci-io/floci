package io.floci.aws.services.emr;

import io.floci.aws.core.common.AppUiRoute;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.testing.ManualClock;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

// It names Floci's port, localhost:4566, and opens no socket.
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class EmrPrestoRoutesTest {

    private static final String CLUSTER = "j-2AXXXXXXGAPLF";
    private static final String HOST = "j-2axxxxxxgaplf.emr-presto.localhost:4566";

    private final EmrService clusters = mock(EmrService.class);
    private final EmrPrestoRoutes routes = new EmrPrestoRoutes(clusters,
            new ManualClock(Instant.parse("2026-11-30T12:00:00Z")));

    @Test
    void aClustersPrestoIsReachedOnItsOwnHost() {
        when(clusters.queryEngineCluster(CLUSTER)).thenReturn(Optional.of(cluster(EmrPresto.ENGINE)));
        when(clusters.queryEngineInterface(CLUSTER, 8889)).thenReturn(Optional.of(
                new ContainerLifecycleManager.EndpointInfo("127.0.0.1", 41234)));

        AppUiRoute route = routes.route(HOST, "https");

        assertEquals("emr-presto", routes.hostLabel());
        assertNull(route.refusal());
        assertEquals(41234, route.port());
        assertEquals(Map.of("X-Forwarded-Proto", "https"), route.headers());
        // A Trino host is none of its routes.
        assertNull(routes.route("j-2axxxxxxgaplf.emr-trino.localhost:4566", "http"));
    }

    @Test
    void aClusterThatRunsTrinoHasNoPrestoToReach() {
        when(clusters.queryEngineCluster(CLUSTER)).thenReturn(Optional.of(cluster(EmrTrino.ENGINE)));

        AppUiRoute route = routes.route(HOST, "http");

        assertEquals(404, route.status());
        assertEquals(String.format(EmrClusterHostRoutes.NO_SUCH_CLUSTER, CLUSTER, "Presto"), route.refusal());
        verify(clusters, never()).queryEngineInterface(anyString(), anyInt());
    }

    @Test
    void aClusterWhosePrestoWouldLetEveryoneInIsReachedByNoOne() {
        when(clusters.queryEngineCluster(CLUSTER)).thenReturn(Optional.of(new EmrService.QueryEngineCluster(
                "000000000000", "us-east-1", CLUSTER, "WAITING", EmrPresto.ENGINE, 8889, false,
                EmrPresto.NO_AUTHENTICATION)));

        AppUiRoute route = routes.route(HOST, "https");

        assertEquals(403, route.status());
        assertEquals(String.format(EmrClusterHostRoutes.NOT_RUN, CLUSTER, "Presto", EmrPresto.NO_AUTHENTICATION),
                route.refusal());
        verify(clusters, never()).queryEngineInterface(anyString(), anyInt());
        verify(clusters, never()).startPrimaryNode(anyString());
    }

    private static EmrService.QueryEngineCluster cluster(EmrQueryEngine engine) {
        return new EmrService.QueryEngineCluster("000000000000", "us-east-1", CLUSTER, "WAITING", engine, 8889);
    }
}
