package io.floci.aws.services.emr;

import io.floci.aws.core.common.AppUiRoute;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.testing.ManualClock;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.time.Instant;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

// It names Floci's port, localhost:4566, and opens no socket.
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class EmrPhoenixRoutesTest {

    private static final String CLUSTER = "j-2AXXXXXXGAPLF";
    private static final String HOST = "j-2axxxxxxgaplf.emr-phoenix.localhost:4566";

    private final EmrService clusters = mock(EmrService.class);
    private final EmrPhoenixRoutes routes = new EmrPhoenixRoutes(clusters,
            new ManualClock(Instant.parse("2026-12-05T12:00:00Z")));

    @Test
    void aClustersQueryServerHasAHostOfItsOwn() {
        assertEquals("emr-phoenix", routes.hostLabel());
        assertEquals("emr", routes.service());
        assertNull(routes.route("j-2axxxxxxgaplf.emr-hbase.localhost:4566", "http"));
    }

    @Test
    void aClusterWithNoPhoenixOfFlocisIsNotFound() {
        when(clusters.phoenixCluster(CLUSTER)).thenReturn(Optional.empty());

        AppUiRoute route = routes.route(HOST, "http");

        assertEquals(404, route.status());
        assertEquals(String.format(EmrClusterHostRoutes.NO_SUCH_CLUSTER, CLUSTER, "Phoenix"), route.refusal());
    }

    @Test
    void aClustersQueryServerRefusedWithIamEnforcementOnSaysWhy() {
        when(clusters.phoenixCluster(CLUSTER)).thenReturn(Optional.of(new EmrClusterHostRoutes.HostedCluster(
                "123456789012", "us-east-1", CLUSTER, "WAITING", EmrPhoenix.QUERY_SERVER_PORT,
                String.format(EmrPhoenix.SERVER_REFUSED, CLUSTER))));

        AppUiRoute route = routes.route(HOST, "http");

        assertEquals(403, route.status());
        assertEquals(String.format(EmrPhoenix.SERVER_REFUSED, CLUSTER), route.refusal());
    }

    @Test
    void itsQueryServerIsReachedOnceThePrimaryNodeIsReadyAndTheNodeStartedUntilThen() {
        when(clusters.phoenixCluster(CLUSTER)).thenReturn(Optional.of(new EmrClusterHostRoutes.HostedCluster(
                "123456789012", "us-east-1", CLUSTER, "WAITING", 8770, null)));
        when(clusters.webInterface(CLUSTER, 8770)).thenReturn(Optional.empty());

        assertEquals(String.format(EmrClusterHostRoutes.NOT_READY, CLUSTER, "Phoenix"),
                routes.route(HOST, "http").refusal());
        verify(clusters).startPrimaryNode(CLUSTER);

        when(clusters.webInterface(CLUSTER, 8770))
                .thenReturn(Optional.of(new ContainerLifecycleManager.EndpointInfo("127.0.0.1", 41234)));
        AppUiRoute route = routes.route(HOST, "http");

        assertNull(route.refusal());
        assertEquals("127.0.0.1", route.host());
        assertEquals(41234, route.port());
    }
}
