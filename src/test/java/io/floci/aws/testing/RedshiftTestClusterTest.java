package io.floci.aws.testing;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.redshift.RedshiftService;
import io.floci.aws.services.redshift.model.Cluster;
import io.floci.aws.services.redshift.model.Endpoint;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class RedshiftTestClusterTest {

    private final RedshiftService service = mock(RedshiftService.class);
    private final AwsException failure = new AwsException("InternalFailure", "Failed to start container", 500);
    private final List<String> requested = new ArrayList<>();

    @Test
    void aCreateThatTheServiceRolledBackDeletesNothing() {
        failTheCreate();
        when(service.describeClusters(null)).thenReturn(List.of());

        AwsException thrown = assertThrows(AwsException.class, () -> RedshiftTestCluster.create(service, "varbyte"));

        assertSame(failure, thrown);
        assertTrue(requested.getFirst().startsWith("varbyte-"), requested.getFirst());
        verify(service, never()).deleteCluster(anyString());
    }

    @Test
    void aCreateThatFailedWithItsClusterLeftDeletesThatCluster() {
        failTheCreate();
        when(service.describeClusters(null)).thenAnswer(call -> List.of(cluster("another"), cluster(requested.getFirst())));

        AwsException thrown = assertThrows(AwsException.class, () -> RedshiftTestCluster.create(service, "varbyte"));

        assertSame(failure, thrown);
        verify(service).deleteCluster(requested.getFirst());
        assertEquals(0, thrown.getSuppressed().length);
    }

    @Test
    void aCleanupThatFailsIsSuppressedUnderTheFailureOfTheCreate() {
        IllegalStateException cleanup = new IllegalStateException("proxy still running");
        failTheCreate();
        when(service.describeClusters(null)).thenAnswer(call -> List.of(cluster(requested.getFirst())));
        when(service.deleteCluster(anyString())).thenThrow(cleanup);

        AwsException thrown = assertThrows(AwsException.class, () -> RedshiftTestCluster.create(service, "varbyte"));

        assertSame(failure, thrown);
        assertArrayEquals(new Throwable[] {cleanup}, thrown.getSuppressed());
    }

    @Test
    void theUrlOfAnotherDatabaseUsesThePortOfTheClusterAndTheLoopbackAddress() {
        Cluster created = cluster("seed");
        created.setEndpoint(new Endpoint("localhost", 5439));
        when(service.createCluster(anyString(), anyString(), anyString(), anyString())).thenReturn(created);

        RedshiftTestCluster cluster = RedshiftTestCluster.create(service, "seed");

        assertEquals("jdbc:postgresql://127.0.0.1:5439/dev", cluster.jdbcUrl());
        assertEquals("jdbc:postgresql://127.0.0.1:5439/test_clone_db", cluster.jdbcUrl("test_clone_db"));
    }

    private void failTheCreate() {
        when(service.createCluster(anyString(), anyString(), anyString(), anyString())).thenAnswer(call -> {
            requested.add(call.getArgument(0));
            throw failure;
        });
    }

    private static Cluster cluster(String identifier) {
        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier(identifier);
        return cluster;
    }
}
