package io.floci.aws.services.emr;

import io.floci.aws.core.common.AppUiRoute;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.testing.ManualClock;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

// It names Floci's port, localhost:4566, and opens no socket.
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class EmrClusterHostRoutesTest {

    private static final String CLUSTER = "j-2AXXXXXXGAPLF";
    private static final String HOST = "j-2axxxxxxgaplf.emr-example.localhost:4566";

    private final EmrService clusters = mock(EmrService.class);
    private final ManualClock clock = new ManualClock(Instant.parse("2026-12-05T12:00:00Z"));
    // The clusters the application runs on, by id, and where Floci reaches each, by id and port.
    private final Map<String, EmrClusterHostRoutes.HostedCluster> hosted = new HashMap<>();
    private final Map<String, ContainerLifecycleManager.EndpointInfo> reached = new HashMap<>();
    // Each address asked for, as id:port.
    private final List<String> asked = new ArrayList<>();
    private final EmrClusterHostRoutes routes = new EmrClusterHostRoutes("emr-example", "Example",
            clusterId -> Optional.ofNullable(hosted.get(clusterId)),
            (clusterId, port) -> {
                asked.add(clusterId + ":" + port);
                return Optional.ofNullable(reached.get(clusterId + ":" + port));
            }, clusters::startPrimaryNode, clock);

    @Test
    void anApplicationOfItsOwnHasHostsOfItsLabelAlone() {
        assertEquals("emr-example", routes.hostLabel());
        assertEquals("emr", routes.service());
        assertNull(routes.route("j-2axxxxxxgaplf.emr-trino.localhost:4566", "http"));
        assertNull(routes.route("emr-example.localhost:4566", "http"));
    }

    @Test
    void aClusterThatDoesNotRunItIsNotFoundByTheApplicationsName() {
        AppUiRoute route = routes.route(HOST, "http");

        assertEquals(404, route.status());
        assertEquals("No EMR cluster " + CLUSTER + " runs Floci's Example.", route.refusal());
    }

    @Test
    void aClusterThatRunsItIsReachedAtTheApplicationsPortOnceItAnswers() {
        hosted.put(CLUSTER, new EmrClusterHostRoutes.HostedCluster("123456789012", "us-east-1", CLUSTER, "WAITING",
                16010, null));

        // Not answering yet: its primary node is started, and the client asked again.
        assertEquals(String.format(EmrClusterHostRoutes.NOT_READY, CLUSTER, "Example"),
                routes.route(HOST, "http").refusal());
        verify(clusters).startPrimaryNode(CLUSTER);

        reached.put(CLUSTER + ":16010", new ContainerLifecycleManager.EndpointInfo("127.0.0.1", 41234));
        AppUiRoute route = routes.route(HOST, "http");

        assertNull(route.refusal());
        assertEquals("127.0.0.1", route.host());
        assertEquals(41234, route.port());
        assertEquals(List.of(CLUSTER + ":16010", CLUSTER + ":16010"), asked);
    }

    @Test
    void anApplicationThatWouldNotKeepOutWhoTheClusterMeansItToIsReachedByNoOne() {
        hosted.put(CLUSTER, new EmrClusterHostRoutes.HostedCluster("123456789012", "us-east-1", CLUSTER, "RUNNING",
                16010, "The Example of EMR cluster " + CLUSTER + " asks for a password Floci cannot check."));

        AppUiRoute route = routes.route(HOST, "http");

        assertEquals(403, route.status());
        assertEquals("The Example of EMR cluster " + CLUSTER + " asks for a password Floci cannot check.",
                route.refusal());
        assertEquals(List.of(), asked);
    }
}
