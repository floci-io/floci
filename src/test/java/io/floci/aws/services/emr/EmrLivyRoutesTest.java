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
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

// It names Floci's port, localhost:4566, and opens no socket.
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class EmrLivyRoutesTest {

    private static final String CLUSTER = "j-2AXXXXXXGAPLF";
    private static final String HOST = "j-2axxxxxxgaplf.emr-livy.localhost:4566";

    private final EmrService clusters = mock(EmrService.class);
    private final EmrLivyRoutes routes = new EmrLivyRoutes(clusters,
            new ManualClock(Instant.parse("2026-12-06T12:00:00Z")));

    @Test
    void aClustersLivyServerHasAHostOfItsOwn() {
        assertEquals("emr-livy", routes.hostLabel());
        assertEquals("emr", routes.service());
        assertNull(routes.route("j-2axxxxxxgaplf.emr-phoenix.localhost:4566", "http"));
    }

    @Test
    void aClusterWithNoLivyOfFlocisIsNotFound() {
        when(clusters.livyCluster(CLUSTER)).thenReturn(Optional.empty());

        AppUiRoute route = routes.route(HOST, "http");

        assertEquals(404, route.status());
        assertEquals(String.format(EmrClusterHostRoutes.NO_SUCH_CLUSTER, CLUSTER, "Livy"), route.refusal());
    }

    @Test
    void aClustersLivyServerRefusedWithIamEnforcementOnSaysWhyAndIsNotStarted() {
        when(clusters.livyCluster(CLUSTER)).thenReturn(Optional.of(new EmrClusterHostRoutes.HostedCluster(
                "123456789012", "us-east-1", CLUSTER, "WAITING", EmrLivy.PORT,
                String.format(EmrLivy.SERVER_REFUSED, CLUSTER))));

        AppUiRoute route = routes.route(HOST, "http");

        assertEquals(403, route.status());
        assertEquals(String.format(EmrLivy.SERVER_REFUSED, CLUSTER), route.refusal());
        verify(clusters, never()).startLivyServer(anyString());
    }

    @Test
    void itsServerIsReachedOnceItAnswersAndStartedUntilThenNotThePrimaryNode() {
        when(clusters.livyCluster(CLUSTER)).thenReturn(Optional.of(new EmrClusterHostRoutes.HostedCluster(
                "123456789012", "us-east-1", CLUSTER, "WAITING", 8999, null)));
        when(clusters.livyInterface(CLUSTER)).thenReturn(Optional.empty());

        assertEquals(String.format(EmrClusterHostRoutes.NOT_READY, CLUSTER, "Livy"),
                routes.route(HOST, "http").refusal());
        verify(clusters).startLivyServer(CLUSTER);
        verify(clusters, never()).startPrimaryNode(anyString());

        when(clusters.livyInterface(CLUSTER))
                .thenReturn(Optional.of(new ContainerLifecycleManager.EndpointInfo("127.0.0.1", 41234)));
        AppUiRoute route = routes.route(HOST, "http");

        assertNull(route.refusal());
        assertEquals("127.0.0.1", route.host());
        assertEquals(41234, route.port());
    }

    @Test
    void anEndedClustersLivyServerIsGone() {
        when(clusters.livyCluster(CLUSTER)).thenReturn(Optional.of(new EmrClusterHostRoutes.HostedCluster(
                "123456789012", "us-east-1", CLUSTER, "TERMINATED", EmrLivy.PORT, null)));

        AppUiRoute route = routes.route(HOST, "http");

        assertEquals(404, route.status());
        assertEquals(String.format(EmrClusterHostRoutes.CLUSTER_ENDED, CLUSTER, "Livy"), route.refusal());
        verify(clusters, never()).startLivyServer(anyString());
    }
}
