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
class EmrZeppelinRoutesTest {

    private static final String CLUSTER = "j-2AXXXXXXGAPLF";
    private static final String HOST = "j-2axxxxxxgaplf.emr-zeppelin.localhost:4566";

    private final EmrService clusters = mock(EmrService.class);
    private final EmrZeppelinRoutes routes = new EmrZeppelinRoutes(clusters,
            new ManualClock(Instant.parse("2026-12-24T12:00:00Z")));

    @Test
    void aClustersZeppelinServerHasAHostOfItsOwn() {
        assertEquals("emr-zeppelin", routes.hostLabel());
        assertEquals("emr", routes.service());
        assertNull(routes.route("j-2axxxxxxgaplf.emr-livy.localhost:4566", "http"));
    }

    @Test
    void aClustersZeppelinServerRefusedWithIamEnforcementOnSaysWhyAndIsNotStarted() {
        when(clusters.zeppelinCluster(CLUSTER)).thenReturn(Optional.of(new EmrClusterHostRoutes.HostedCluster(
                "123456789012", "us-east-1", CLUSTER, "WAITING", EmrZeppelin.PORT,
                String.format(EmrZeppelin.SERVER_REFUSED, CLUSTER))));

        AppUiRoute route = routes.route(HOST, "http");

        assertEquals(403, route.status());
        assertEquals(String.format(EmrZeppelin.SERVER_REFUSED, CLUSTER), route.refusal());
        verify(clusters, never()).startZeppelinServer(anyString());
    }

    @Test
    void itsServerIsReachedOnceItAnswersAndStartedUntilThen() {
        when(clusters.zeppelinCluster(CLUSTER)).thenReturn(Optional.of(new EmrClusterHostRoutes.HostedCluster(
                "123456789012", "us-east-1", CLUSTER, "WAITING", 9001, null)));
        when(clusters.zeppelinInterface(CLUSTER)).thenReturn(Optional.empty());

        assertEquals(String.format(EmrClusterHostRoutes.NOT_READY, CLUSTER, "Zeppelin"),
                routes.route(HOST, "http").refusal());
        verify(clusters).startZeppelinServer(CLUSTER);
        verify(clusters, never()).startLivyServer(anyString());

        when(clusters.zeppelinInterface(CLUSTER))
                .thenReturn(Optional.of(new ContainerLifecycleManager.EndpointInfo("127.0.0.1", 41234)));
        AppUiRoute route = routes.route(HOST, "http");

        assertNull(route.refusal());
        assertEquals("127.0.0.1", route.host());
        assertEquals(41234, route.port());
    }
}
