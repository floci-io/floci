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
class EmrHbaseRoutesTest {

    private static final String CLUSTER = "j-2AXXXXXXGAPLF";
    private static final String HOST = "j-2axxxxxxgaplf.emr-hbase.localhost:4566";

    private final EmrService clusters = mock(EmrService.class);
    private final EmrHbaseRoutes routes = new EmrHbaseRoutes(clusters,
            new ManualClock(Instant.parse("2026-12-05T12:00:00Z")));

    @Test
    void aClustersHbaseHasAHostOfItsOwn() {
        assertEquals("emr-hbase", routes.hostLabel());
        assertEquals("emr", routes.service());
        assertNull(routes.route("j-2axxxxxxgaplf.emr-trino.localhost:4566", "http"));
    }

    @Test
    void aClusterWithNoHbaseOfFlocisIsNotFound() {
        when(clusters.hbaseCluster(CLUSTER)).thenReturn(Optional.empty());

        AppUiRoute route = routes.route(HOST, "http");

        assertEquals(404, route.status());
        assertEquals(String.format(EmrClusterHostRoutes.NO_SUCH_CLUSTER, CLUSTER, "HBase"), route.refusal());
    }

    @Test
    void itsMastersWebInterfaceIsReachedOnceThePrimaryNodeIsReadyAndTheNodeStartedUntilThen() {
        when(clusters.hbaseCluster(CLUSTER)).thenReturn(Optional.of(new EmrClusterHostRoutes.HostedCluster(
                "123456789012", "us-east-1", CLUSTER, "WAITING", EmrHbase.MASTER_UI_PORT, null)));
        when(clusters.webInterface(CLUSTER, 16010)).thenReturn(Optional.empty());

        assertEquals(String.format(EmrClusterHostRoutes.NOT_READY, CLUSTER, "HBase"),
                routes.route(HOST, "http").refusal());
        verify(clusters).startPrimaryNode(CLUSTER);

        when(clusters.webInterface(CLUSTER, 16010))
                .thenReturn(Optional.of(new ContainerLifecycleManager.EndpointInfo("127.0.0.1", 41234)));
        AppUiRoute route = routes.route(HOST, "http");

        assertNull(route.refusal());
        assertEquals("127.0.0.1", route.host());
        assertEquals(41234, route.port());
    }
}
