package io.floci.aws.services.rds;

import io.floci.aws.core.common.AwsEndpoints;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.rds.model.DatabaseEngine;
import io.floci.aws.services.rds.model.DbCluster;
import io.floci.aws.services.rds.model.DbClusterEndpoint;
import io.floci.aws.services.rds.model.DbEndpoint;
import io.floci.aws.services.rds.model.DbInstance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.sameInstance;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RdsEndpointLocatorTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";

    private RdsService rdsService;
    private RdsEndpointLocator locator;

    @BeforeEach
    void setUp() {
        rdsService = mock(RdsService.class);
        when(rdsService.listDbInstances(isNull(), eq(REGION))).thenReturn(List.of());
        when(rdsService.listDbClusters(isNull(), eq(REGION))).thenReturn(List.of());
        locator = new RdsEndpointLocator(rdsService);
    }

    @Test
    void findsAnInstanceByTheEndpointFlociReports() {
        DbInstance instance = instance("pg-1", "localhost", 15432);
        when(rdsService.listDbInstances(isNull(), eq(REGION))).thenReturn(List.of(instance));

        Optional<RdsEndpointLocator.Match> match = locator.find(ACCOUNT, REGION, "LOCALHOST", 15432);

        assertThat(match.orElseThrow().instance(), sameInstance(instance));
        assertThat(match.get().engine(), equalTo(DatabaseEngine.POSTGRES));
    }

    @Test
    void findsAnInstanceByItsAwsShapedHostOnTheConnectablePort() {
        DbInstance instance = instance("pg-1", "localhost", 15432);
        when(rdsService.listDbInstances(isNull(), eq(REGION))).thenReturn(List.of(instance));
        when(rdsService.connectablePort(instance)).thenReturn(5432);
        String awsHost = AwsEndpoints.rdsInstanceHost("pg-1", ACCOUNT, REGION);

        assertTrue(locator.find(ACCOUNT, REGION, awsHost, 5432).isPresent());
        assertTrue(locator.find(ACCOUNT, REGION, awsHost, 9999).isEmpty());
    }

    @Test
    void findsAClusterByItsReaderEndpointAndItsCustomEndpoints() {
        DbCluster cluster = cluster("aurora-1");
        cluster.setReaderEndpoint(new DbEndpoint("aurora-1-ro.local", 5432));
        DbClusterEndpoint custom = new DbClusterEndpoint();
        custom.setEndpoint("reports.cluster-custom.local");
        when(rdsService.listDbClusters(isNull(), eq(REGION))).thenReturn(List.of(cluster));
        when(rdsService.connectablePort(cluster)).thenReturn(5432);
        when(rdsService.describeDbClusterEndpoints(eq(REGION), eq("aurora-1"), isNull(), isNull(), isNull(),
                isNull())).thenReturn(new RdsService.ClusterEndpointPage(List.of(custom), null));

        assertThat(locator.find(ACCOUNT, REGION, "aurora-1-ro.local", 5432).orElseThrow().cluster(),
                sameInstance(cluster));
        assertThat(locator.find(ACCOUNT, REGION, "reports.cluster-custom.local", 5432).orElseThrow().cluster(),
                sameInstance(cluster));
        assertTrue(locator.find(ACCOUNT, REGION, "unknown.local", 5432).isEmpty());
    }

    @Test
    void aClusterWithoutCustomEndpointsIsNotAMatch() {
        DbCluster cluster = cluster("aurora-1");
        when(rdsService.listDbClusters(isNull(), eq(REGION))).thenReturn(List.of(cluster));
        when(rdsService.connectablePort(cluster)).thenReturn(5432);
        when(rdsService.describeDbClusterEndpoints(eq(REGION), eq("aurora-1"), isNull(), isNull(), isNull(),
                isNull())).thenThrow(new AwsException("DBClusterNotFoundFault", "gone", 404));

        assertTrue(locator.find(ACCOUNT, REGION, "other.local", 5432).isEmpty());
    }

    @Test
    void anyOtherFailureToDescribeCustomEndpointsPropagates() {
        DbCluster cluster = cluster("aurora-1");
        when(rdsService.listDbClusters(isNull(), eq(REGION))).thenReturn(List.of(cluster));
        when(rdsService.connectablePort(cluster)).thenReturn(5432);
        when(rdsService.describeDbClusterEndpoints(eq(REGION), eq("aurora-1"), isNull(), isNull(), isNull(),
                isNull())).thenThrow(new AwsException("AccessDeniedException", "no", 403));

        AwsException error = assertThrows(AwsException.class,
                () -> locator.find(ACCOUNT, REGION, "other.local", 5432));
        assertThat(error.getErrorCode(), equalTo("AccessDeniedException"));
    }

    @Test
    void ensureRuntimeKeepsARunningInstanceAndStartsAStoppedOne() {
        DbInstance running = instance("pg-1", "localhost", 15432);
        running.setContainerHost("pg-1.internal");
        running.setContainerPort(5432);
        when(rdsService.instanceBackendRuntimeId(running)).thenReturn("runtime-1");

        assertThat(locator.ensureRuntime(new RdsEndpointLocator.Match(running, null), REGION).orElseThrow(),
                equalTo("runtime-1"));
        verify(rdsService, never()).ensureInstanceBackend("pg-1", REGION);

        DbInstance stopped = instance("pg-2", "localhost", 15433);
        DbInstance started = instance("pg-2", "localhost", 15433);
        started.setContainerHost("pg-2.internal");
        started.setContainerPort(5432);
        when(rdsService.ensureInstanceBackend("pg-2", REGION)).thenReturn(started);
        when(rdsService.instanceBackendRuntimeId(started)).thenReturn("runtime-2");

        assertThat(locator.ensureRuntime(new RdsEndpointLocator.Match(stopped, null), REGION).orElseThrow(),
                equalTo("runtime-2"));
    }

    @Test
    void ensureRuntimeIsEmptyWhenTheClusterHasNoContainer() {
        DbCluster cluster = cluster("aurora-1");
        when(rdsService.ensureClusterBackend("aurora-1", REGION)).thenReturn(cluster);

        assertTrue(locator.ensureRuntime(new RdsEndpointLocator.Match(null, cluster), REGION).isEmpty());
    }

    @Test
    void regionOfHostReadsOnlyAwsShapedRdsHosts() {
        assertThat(RdsEndpointLocator.regionOfHost("db.abc123.us-west-2.rds.amazonaws.com"), equalTo("us-west-2"));
        assertThat(RdsEndpointLocator.regionOfHost("db.abc123.cn-north-1.rds.amazonaws.com.cn."),
                equalTo("cn-north-1"));
        assertThat(RdsEndpointLocator.regionOfHost("db.abc123.us-west-2.rds.example.com"), nullValue());
        assertThat(RdsEndpointLocator.regionOfHost("localhost"), nullValue());
        assertThat(RdsEndpointLocator.regionOfHost(null), nullValue());
    }

    private static DbInstance instance(String identifier, String host, int port) {
        DbInstance instance = new DbInstance();
        instance.setDbInstanceIdentifier(identifier);
        instance.setDbInstanceArn("arn:aws:rds:us-east-1:000000000000:db:" + identifier);
        instance.setEngine(DatabaseEngine.POSTGRES);
        instance.setEndpoint(new DbEndpoint(host, port));
        return instance;
    }

    private static DbCluster cluster(String identifier) {
        DbCluster cluster = new DbCluster();
        cluster.setDbClusterIdentifier(identifier);
        cluster.setDbClusterArn("arn:aws:rds:us-east-1:000000000000:cluster:" + identifier);
        cluster.setEngine(DatabaseEngine.POSTGRES);
        cluster.setEndpoint(new DbEndpoint(identifier + ".local", 5432));
        return cluster;
    }
}
