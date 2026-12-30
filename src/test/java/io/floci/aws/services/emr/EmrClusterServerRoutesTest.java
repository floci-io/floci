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
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The hosts of a cluster's own that reach the servers it runs as commands, Livy's, Zeppelin's and Oozie's, each
 * routing to its own application's server alone.
 */
// It names Floci's port, localhost:4566, and opens no socket.
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class EmrClusterServerRoutesTest {

    private static final String CLUSTER = "j-2AXXXXXXGAPLF";
    private static final Clock CLOCK = new ManualClock(Instant.parse("2026-12-24T12:00:00Z"));

    /**
     * A server's routes, as {@code routes} makes them on the service, its host's label, its application, its port and
     * why IAM enforcement refuses it, and the service's methods that look its cluster up, reach it, and start it.
     */
    record Server(String label, String application, int port, String refused,
                  BiFunction<EmrService, Clock, EmrClusterHostRoutes> routes,
                  BiFunction<EmrService, String, Optional<EmrClusterHostRoutes.HostedCluster>> cluster,
                  BiFunction<EmrService, String, Optional<ContainerLifecycleManager.EndpointInfo>> endpoint,
                  BiConsumer<EmrService, String> start) {

        String host() {
            return CLUSTER.toLowerCase(Locale.ROOT) + "." + label + ".localhost:4566";
        }

        @Override
        public String toString() {
            return application;
        }
    }

    static final List<Server> SERVERS = List.of(
            new Server(EmrLivy.HOST_LABEL, "Livy", EmrLivy.PORT, EmrLivy.SERVER_REFUSED, EmrLivyRoutes::new,
                    EmrService::livyCluster, EmrService::livyInterface, EmrService::startLivyServer),
            new Server(EmrZeppelin.HOST_LABEL, "Zeppelin", EmrZeppelin.PORT, EmrZeppelin.SERVER_REFUSED,
                    EmrZeppelinRoutes::new, EmrService::zeppelinCluster, EmrService::zeppelinInterface,
                    EmrService::startZeppelinServer),
            new Server(EmrOozie.HOST_LABEL, "Oozie", EmrOozie.PORT, EmrOozie.SERVER_REFUSED, EmrOozieRoutes::new,
                    EmrService::oozieCluster, EmrService::oozieInterface, EmrService::startOozieServer));

    private final EmrService clusters = mock(EmrService.class);

    static List<Server> servers() {
        return SERVERS;
    }

    @ParameterizedTest
    @MethodSource("servers")
    void aClustersServerHasAHostOfItsOwn(Server server) {
        EmrClusterHostRoutes routes = server.routes().apply(clusters, CLOCK);

        assertEquals(server.label(), routes.hostLabel());
        assertEquals("emr", routes.service());
        assertNull(routes.route(CLUSTER.toLowerCase(Locale.ROOT) + ".emr-phoenix.localhost:4566", "http"));
    }

    @ParameterizedTest
    @MethodSource("servers")
    void aClusterWithNoServerOfFlocisIsNotFound(Server server) {
        when(server.cluster().apply(clusters, CLUSTER)).thenReturn(Optional.empty());

        AppUiRoute route = server.routes().apply(clusters, CLOCK).route(server.host(), "http");

        assertEquals(404, route.status());
        assertEquals(String.format(EmrClusterHostRoutes.NO_SUCH_CLUSTER, CLUSTER, server.application()),
                route.refusal());
    }

    @ParameterizedTest
    @MethodSource("servers")
    void aClustersServerRefusedWithIamEnforcementOnSaysWhyAndIsNotStarted(Server server) {
        when(server.cluster().apply(clusters, CLUSTER)).thenReturn(Optional.of(new EmrClusterHostRoutes.HostedCluster(
                "123456789012", "us-east-1", CLUSTER, "WAITING", server.port(),
                String.format(server.refused(), CLUSTER))));

        AppUiRoute route = server.routes().apply(clusters, CLOCK).route(server.host(), "http");

        assertEquals(403, route.status());
        assertEquals(String.format(server.refused(), CLUSTER), route.refusal());
        server.start().accept(verify(clusters, never()), anyString());
    }

    @ParameterizedTest
    @MethodSource("servers")
    void itsServerIsReachedOnceItAnswersAndStartedUntilThenNoOtherServerNorThePrimaryNode(Server server) {
        EmrClusterHostRoutes routes = server.routes().apply(clusters, CLOCK);
        when(server.cluster().apply(clusters, CLUSTER)).thenReturn(Optional.of(new EmrClusterHostRoutes.HostedCluster(
                "123456789012", "us-east-1", CLUSTER, "WAITING", 9001, null)));
        when(server.endpoint().apply(clusters, CLUSTER)).thenReturn(Optional.empty());

        assertEquals(String.format(EmrClusterHostRoutes.NOT_READY, CLUSTER, server.application()),
                routes.route(server.host(), "http").refusal());
        server.start().accept(verify(clusters), CLUSTER);
        verify(clusters, never()).startPrimaryNode(anyString());
        for (Server other : SERVERS) {
            if (other != server) {
                other.start().accept(verify(clusters, never()), anyString());
            }
        }

        when(server.endpoint().apply(clusters, CLUSTER))
                .thenReturn(Optional.of(new ContainerLifecycleManager.EndpointInfo("127.0.0.1", 41234)));
        AppUiRoute route = routes.route(server.host(), "http");

        assertNull(route.refusal());
        assertEquals("127.0.0.1", route.host());
        assertEquals(41234, route.port());
    }

    @ParameterizedTest
    @MethodSource("servers")
    void anEndedClustersServerIsGone(Server server) {
        when(server.cluster().apply(clusters, CLUSTER)).thenReturn(Optional.of(new EmrClusterHostRoutes.HostedCluster(
                "123456789012", "us-east-1", CLUSTER, "TERMINATED", server.port(), null)));

        AppUiRoute route = server.routes().apply(clusters, CLOCK).route(server.host(), "http");

        assertEquals(404, route.status());
        assertEquals(String.format(EmrClusterHostRoutes.CLUSTER_ENDED, CLUSTER, server.application()),
                route.refusal());
        server.start().accept(verify(clusters, never()), anyString());
    }
}
