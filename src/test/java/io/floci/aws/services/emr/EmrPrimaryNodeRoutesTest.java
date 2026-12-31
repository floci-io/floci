package io.floci.aws.services.emr;

import io.floci.aws.core.common.AppUiRoute;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.testing.ManualClock;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.BiFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The hosts of a cluster's own that reach what its primary node runs, Flink's history server, Hue and JupyterHub, each
 * starting the node where it is not ready.
 */
// It names Floci's port, localhost:4566, and opens no socket.
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class EmrPrimaryNodeRoutesTest {

    private static final String CLUSTER = "j-2AXXXXXXGAPLF";
    private static final Clock CLOCK = new ManualClock(Instant.parse("2026-12-09T06:00:00Z"));

    /**
     * What a primary node runs, as {@code routes} makes its routes on the service: its host's label, its application,
     * its port and why IAM enforcement refuses it, the service's methods that look its cluster up and reach it, how
     * long a request waits on it, null for as long as Floci's proxy waits on any interface, and whether it serves
     * HTTPS, as the service says of its cluster.
     */
    record NodeUi(String label, String application, int port, String refused,
                  BiFunction<EmrService, Clock, EmrClusterHostRoutes> routes,
                  BiFunction<EmrService, String, Optional<EmrClusterHostRoutes.HostedCluster>> cluster,
                  Reach endpoint, Duration idleTimeout, boolean tls) {

        String host() {
            return CLUSTER.toLowerCase(Locale.ROOT) + "." + label + ".localhost:4566";
        }

        @Override
        public String toString() {
            return application;
        }
    }

    /** A service's method that reaches a cluster's port. */
    interface Reach {
        Optional<ContainerLifecycleManager.EndpointInfo> at(EmrService clusters, String clusterId, int port);
    }

    private final EmrService clusters = mock(EmrService.class);

    static List<NodeUi> nodeUis() {
        return List.of(
                new NodeUi(EmrFlink.HOST_LABEL, EmrFlink.APPLICATION, EmrFlink.HISTORY_WEB_PORT, EmrFlink.UI_REFUSED,
                        EmrFlinkRoutes::new, EmrService::flinkCluster, EmrService::webInterface, null, false),
                // As long as Hue itself waits, as a notebook's session opens, and over HTTPS where the cluster's
                // in-transit encryption gives it the node's certificates.
                new NodeUi(EmrHue.HOST_LABEL, EmrHue.APPLICATION, EmrHue.DEFAULT_PORT, EmrHue.UI_REFUSED,
                        EmrHueRoutes::new, EmrService::hueCluster, EmrService::hueInterface, EmrHue.REQUEST_TIMEOUT,
                        true),
                // HTTPS, with the certificate the cluster made for itself, as on EMR.
                new NodeUi(EmrJupyterHub.HOST_LABEL, EmrJupyterHub.APPLICATION, EmrJupyterHub.PORT,
                        EmrJupyterHub.UI_REFUSED, EmrJupyterHubRoutes::new, EmrService::jupyterHubCluster,
                        EmrService::jupyterHubInterface, null, true));
    }

    @ParameterizedTest
    @MethodSource("nodeUis")
    void aClustersUiHasAHostOfItsOwn(NodeUi ui) {
        EmrClusterHostRoutes routes = ui.routes().apply(clusters, CLOCK);

        assertEquals(ui.label(), routes.hostLabel());
        assertEquals("emr", routes.service());
        assertNull(routes.route(CLUSTER.toLowerCase(Locale.ROOT) + ".emr-hbase.localhost:4566", "http"));
    }

    @ParameterizedTest
    @MethodSource("nodeUis")
    void aClusterWithNoUiOfFlocisIsNotFound(NodeUi ui) {
        when(ui.cluster().apply(clusters, CLUSTER)).thenReturn(Optional.empty());

        AppUiRoute route = ui.routes().apply(clusters, CLOCK).route(ui.host(), "http");

        assertEquals(404, route.status());
        assertEquals(String.format(EmrClusterHostRoutes.NO_SUCH_CLUSTER, CLUSTER, ui.application()), route.refusal());
    }

    @ParameterizedTest
    @MethodSource("nodeUis")
    void aClustersUiRefusedWithIamEnforcementOnSaysWhyAndStartsNothing(NodeUi ui) {
        when(ui.cluster().apply(clusters, CLUSTER)).thenReturn(Optional.of(new EmrClusterHostRoutes.HostedCluster(
                "123456789012", "us-east-1", CLUSTER, "WAITING", ui.port(), String.format(ui.refused(), CLUSTER))));

        AppUiRoute route = ui.routes().apply(clusters, CLOCK).route(ui.host(), "http");

        assertEquals(403, route.status());
        assertEquals(String.format(ui.refused(), CLUSTER), route.refusal());
        assertFalse(route.tls());
        verify(clusters, never()).startPrimaryNode(anyString());
    }

    @ParameterizedTest
    @MethodSource("nodeUis")
    void itsUiIsReachedAtItsPortOnceItAnswersAndThePrimaryNodeStartedUntilThen(NodeUi ui) {
        EmrClusterHostRoutes routes = ui.routes().apply(clusters, CLOCK);
        when(ui.cluster().apply(clusters, CLUSTER)).thenReturn(Optional.of(new EmrClusterHostRoutes.HostedCluster(
                "123456789012", "us-east-1", CLUSTER, "WAITING", 18082, ui.tls(), null)));
        when(ui.endpoint().at(clusters, CLUSTER, 18082)).thenReturn(Optional.empty());

        assertEquals(String.format(EmrClusterHostRoutes.NOT_READY, CLUSTER, ui.application()),
                routes.route(ui.host(), "http").refusal());
        verify(clusters).startPrimaryNode(CLUSTER);

        when(ui.endpoint().at(clusters, CLUSTER, 18082))
                .thenReturn(Optional.of(new ContainerLifecycleManager.EndpointInfo("127.0.0.1", 41234)));
        AppUiRoute route = routes.route(ui.host(), "http");

        assertNull(route.refusal());
        assertEquals("127.0.0.1", route.host());
        assertEquals(41234, route.port());
        assertEquals(ui.idleTimeout(), route.idleTimeout());
        assertEquals(ui.tls(), route.tls());
    }

    @ParameterizedTest
    @MethodSource("nodeUis")
    void anEndedClustersUiIsGone(NodeUi ui) {
        when(ui.cluster().apply(clusters, CLUSTER)).thenReturn(Optional.of(new EmrClusterHostRoutes.HostedCluster(
                "123456789012", "us-east-1", CLUSTER, "TERMINATED", ui.port(), null)));

        AppUiRoute route = ui.routes().apply(clusters, CLOCK).route(ui.host(), "http");

        assertEquals(404, route.status());
        assertEquals(String.format(EmrClusterHostRoutes.CLUSTER_ENDED, CLUSTER, ui.application()), route.refusal());
        verify(clusters, never()).startPrimaryNode(anyString());
    }
}
