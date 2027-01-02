package io.floci.aws.services.redshift;

import com.github.dockerjava.api.exception.DockerException;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.core.common.docker.ContainerRejectedException;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsService;
import io.floci.aws.services.dynamodb.DynamoDbFacade;
import io.floci.aws.services.dynamodb.backend.DynamoDbApiStreamReader;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations;
import io.floci.aws.services.dynamodb.backend.DynamoDbStreamReader.CheckpointLifetime;
import io.floci.aws.services.dynamodb.backend.DynamoDbTableAccess;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.rds.proxy.PasswordValidator;
import io.floci.aws.services.redshift.container.RedshiftContainerHandle;
import io.floci.aws.services.redshift.container.RedshiftContainerManager;
import io.floci.aws.services.redshift.metrics.RedshiftMetricTarget;
import io.floci.aws.services.redshift.model.Cluster;
import io.floci.aws.services.redshift.model.ClusterParameterGroup;
import io.floci.aws.services.redshift.model.ClusterSubnetGroup;
import io.floci.aws.services.redshift.model.Endpoint;
import io.floci.aws.services.redshift.model.Integration;
import io.floci.aws.services.redshift.model.Parameter;
import io.floci.aws.services.redshift.model.ResizeStatus;
import io.floci.aws.services.redshift.model.Snapshot;
import io.floci.aws.services.redshift.model.SnapshotCopyGrant;
import io.floci.aws.services.redshift.model.SnapshotSchedule;
import io.floci.aws.services.redshift.proxy.RedshiftProxyManager;
import io.floci.aws.services.redshiftserverless.RedshiftServerlessService;
import io.floci.aws.services.redshiftserverless.model.Namespace;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.secretsmanager.SecretsManagerService;
import io.floci.aws.services.secretsmanager.model.Secret;
import io.floci.aws.testing.ParkingStore;
import io.floci.core.docker.DockerHostResolver;
import io.floci.core.xml.XmlParser;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.floci.aws.testing.InlineMocks.inlineMock;
import static io.floci.aws.testing.ParkingStoreAssertions.assertOperationWaitsForParkedStore;
import static io.floci.aws.testing.ThreadStates.awaitBlockedOrDone;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.*;

class RedshiftServiceTest {

    @Test
    void pauseAndResumePreserveEndpointAndReservePort() {
        Cluster cluster = lifecycleCluster("available");
        Endpoint original = cluster.getEndpoint();
        service.reserveProxyPort(7107);
        when(cm.resume("111111111111", "warehouse", "admin", "dev"))
                .thenReturn(new RedshiftContainerHandle("original", "warehouse", "backend", 5433));

        assertSame(cluster, service.pauseCluster("warehouse"));
        assertEquals("paused", cluster.getClusterStatus());
        assertNull(cluster.getContainerHost());
        assertEquals(0, cluster.getContainerPort());
        assertFalse(service.reserveProxyPort(7107));
        InOrder order = inOrder(proxyManager, cm);
        order.verify(proxyManager).stopProxy("111111111111:warehouse");
        order.verify(cm).pause("111111111111", "warehouse");

        assertSame(cluster, service.resumeCluster("warehouse"));
        assertEquals("available", cluster.getClusterStatus());
        assertEquals(original.getAddress(), cluster.getEndpoint().getAddress());
        assertEquals(original.getPort(), cluster.getEndpoint().getPort());
        assertEquals(5433, cluster.getContainerPort());
        order.verify(cm).resume("111111111111", "warehouse", "admin", "dev");
        order.verify(proxyManager).startProxy(eq("111111111111:warehouse"), eq(7107),
                eq("backend"), eq(5433), eq("localhost"), eq("admin"), eq("Secret123"), eq("dev"),
                any(), anyList(), isNull(), any());
        verify(cm, never()).stop(anyString(), anyString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"creating", "deleting", "failed", "unavailable", "pausing", "resuming"})
    void pauseAndResumeRejectInvalidStates(String state) {
        lifecycleCluster(state);
        assertEquals("InvalidClusterState", assertThrows(AwsException.class,
                () -> service.pauseCluster("warehouse")).getErrorCode());
        assertEquals("InvalidClusterState", assertThrows(AwsException.class,
                () -> service.resumeCluster("warehouse")).getErrorCode());
        verifyNoInteractions(cm, proxyManager);
    }

    @Test
    void pauseAndResumeRejectMissingClusterAndRepeatedOperations() {
        assertEquals("ClusterNotFound", assertThrows(AwsException.class,
                () -> service.pauseCluster("missing")).getErrorCode());
        assertEquals("ClusterNotFound", assertThrows(AwsException.class,
                () -> service.resumeCluster("missing")).getErrorCode());
        Cluster cluster = lifecycleCluster("paused");
        assertEquals("InvalidClusterState", assertThrows(AwsException.class,
                () -> service.pauseCluster("warehouse")).getErrorCode());
        cluster.setClusterStatus("available");
        assertEquals("InvalidClusterState", assertThrows(AwsException.class,
                () -> service.resumeCluster("warehouse")).getErrorCode());
    }

    @Test
    void resizeClusterUpdatesMetadataForElasticAndClassicResizes() {
        Cluster cluster = lifecycleCluster("available");
        cluster.setNumberOfNodes(2);

        Cluster elastic = service.resizeCluster("warehouse", null, "ra3.4xlarge", 4, null);
        assertSame(cluster, elastic);
        assertEquals("available", elastic.getClusterStatus());
        assertEquals("ra3.4xlarge", elastic.getNodeType());
        assertEquals(4, elastic.getNumberOfNodes());
        ResizeStatus elasticStatus = service.describeResize("warehouse");
        assertEquals("ElasticResize", elasticStatus.getResizeType());
        assertEquals("SUCCEEDED", elasticStatus.getStatus());
        assertEquals("ra3.4xlarge", elasticStatus.getTargetNodeType());
        assertEquals(4, elasticStatus.getTargetNumberOfNodes());
        assertEquals("multi-node", elasticStatus.getTargetClusterType());
        assertEquals(100.0, elasticStatus.getDataTransferProgressPercent());

        Cluster elasticFalse = service.resizeCluster("warehouse", null, null, 3, false);
        assertEquals(3, elasticFalse.getNumberOfNodes());
        assertEquals("ElasticResize", service.describeResize("warehouse").getResizeType());

        Cluster classic = service.resizeCluster("warehouse", "single-node", "dc2.large", null, true);
        assertEquals("dc2.large", classic.getNodeType());
        assertEquals(1, classic.getNumberOfNodes());
        ResizeStatus classicStatus = service.describeResize("warehouse");
        assertEquals("ClassicResize", classicStatus.getResizeType());
        assertEquals("single-node", classicStatus.getTargetClusterType());
        assertEquals(1, classicStatus.getTargetNumberOfNodes());

        cluster.setNumberOfNodes(2);
        Cluster multiNodeKeepCount = service.resizeCluster("warehouse", "multi-node", "ra3.16xlarge", null, null);
        assertEquals("ra3.16xlarge", multiNodeKeepCount.getNodeType());
        assertEquals(2, multiNodeKeepCount.getNumberOfNodes());
        assertEquals("multi-node", service.describeResize("warehouse").getTargetClusterType());

        verify(clusterBackend, atLeast(4)).put("warehouse", cluster);
        verify(clusterBackend, atLeast(4)).flush();
        verifyNoInteractions(cm, proxyManager);
    }

    @Test
    void resizeDescribeAndCancelEnforceStateAndOptionFaults() {
        assertEquals("ClusterNotFound", assertThrows(AwsException.class,
                () -> service.resizeCluster("missing", null, "dc2.8xlarge", null, null)).getErrorCode());
        assertEquals("ClusterNotFound", assertThrows(AwsException.class,
                () -> service.describeResize("missing")).getErrorCode());
        assertEquals("ClusterNotFound", assertThrows(AwsException.class,
                () -> service.cancelResize("missing")).getErrorCode());

        Cluster cluster = lifecycleCluster("available");
        cluster.setNodeType("dc2.large");
        AwsException missingDescribe = assertThrows(AwsException.class, () -> service.describeResize("warehouse"));
        assertEquals("ResizeNotFound", missingDescribe.getErrorCode());
        assertEquals(404, missingDescribe.getHttpStatus());
        AwsException missingCancel = assertThrows(AwsException.class, () -> service.cancelResize("warehouse"));
        assertEquals("ResizeNotFound", missingCancel.getErrorCode());
        assertEquals(404, missingCancel.getHttpStatus());

        assertEquals("UnsupportedOptionFault", assertThrows(AwsException.class,
                () -> service.resizeCluster("warehouse", "bad-type", null, null, null)).getErrorCode());
        assertEquals("UnsupportedOptionFault", assertThrows(AwsException.class,
                () -> service.resizeCluster("warehouse", "single-node", null, 2, null)).getErrorCode());
        assertEquals("UnsupportedOptionFault", assertThrows(AwsException.class,
                () -> service.resizeCluster("warehouse", "multi-node", null, 1, null)).getErrorCode());
        assertEquals("UnsupportedOptionFault", assertThrows(AwsException.class,
                () -> service.resizeCluster("warehouse", "multi-node", null, null, null)).getErrorCode());
        assertEquals("UnsupportedOptionFault", assertThrows(AwsException.class,
                () -> service.resizeCluster("warehouse", null, null, 0, null)).getErrorCode());
        assertEquals("UnsupportedOptionFault", assertThrows(AwsException.class,
                () -> service.resizeCluster("warehouse", null, null, null, null)).getErrorCode());
        assertEquals("UnsupportedOptionFault", assertThrows(AwsException.class,
                () -> service.resizeCluster("warehouse", null, "dc2.large", 1, null)).getErrorCode());

        cluster.setClusterStatus("paused");
        assertEquals("InvalidClusterState", assertThrows(AwsException.class,
                () -> service.resizeCluster("warehouse", null, "dc2.8xlarge", null, null)).getErrorCode());

        cluster.setClusterStatus("available");
        service.resizeCluster("warehouse", null, "dc2.8xlarge", null, null);
        assertEquals("InvalidClusterState", assertThrows(AwsException.class,
                () -> service.cancelResize("warehouse")).getErrorCode());

        cluster.setAutomatedSnapshotRetentionPeriod(0);
        assertEquals("InvalidParameterValue", assertThrows(AwsException.class,
                () -> service.resizeCluster("warehouse", null, "ra3.4xlarge", null, null)).getErrorCode());
        assertEquals("dc2.8xlarge", cluster.getNodeType());
    }

    @Test
    void cancelResizeHandlesInProgressAndNonCancelableResizes() {
        Cluster cluster = lifecycleCluster("resizing");
        ResizeStatus nonCancelable = new ResizeStatus();
        nonCancelable.setStatus("IN_PROGRESS");
        nonCancelable.setResizeType("ClassicResize");
        nonCancelable.setAllowCancelResize(false);
        cluster.setLastResize(nonCancelable);

        assertEquals("UnsupportedOperation", assertThrows(AwsException.class,
                () -> service.cancelResize("warehouse")).getErrorCode());
        assertEquals("resizing", cluster.getClusterStatus());

        nonCancelable.setAllowCancelResize(true);
        ResizeStatus cancelled = service.cancelResize("warehouse");
        assertEquals("CANCELLING", cancelled.getStatus());
        assertEquals("available", cluster.getClusterStatus());
        assertFalse(cancelled.isAllowCancelResize());
        verify(clusterBackend).put("warehouse", cluster);
        verify(clusterBackend).flush();
    }

    @Test
    void modifyClusterStoresNumberOfNodesAndRejectsNonPositive() {
        Cluster cluster = lifecycleCluster("available");

        Cluster modified = service.modifyCluster("warehouse", null, 3, null, null, null, null);
        assertEquals(3, modified.getNumberOfNodes());
        ResizeStatus resize = modified.getLastResize();
        assertNotNull(resize);
        assertEquals("SUCCEEDED", resize.getStatus());
        assertEquals("ClassicResize", resize.getResizeType());
        assertEquals(3, resize.getTargetNumberOfNodes());
        assertEquals("multi-node", resize.getTargetClusterType());

        assertEquals("InvalidParameterValue", assertThrows(AwsException.class,
                () -> service.modifyCluster("warehouse", null, 0, "NewPass123", null, null, null)).getErrorCode());
        assertEquals("InvalidParameterValue", assertThrows(AwsException.class,
                () -> service.modifyCluster("warehouse", null, 2, "NewPass123", null, null, null, null,
                        "single-node")).getErrorCode());
        assertEquals("InvalidParameterValue", assertThrows(AwsException.class,
                () -> service.modifyCluster("warehouse", null, 1, "NewPass123", null, null, null, null,
                        "multi-node")).getErrorCode());
        assertEquals("Secret123", cluster.getMasterPassword());
        verify(cm, never()).alterUserPassword(anyString(), anyString(), anyString(), anyString());

        Cluster single = service.modifyCluster("warehouse", null, null, null, null, null, null, null, "single-node");
        assertEquals(1, single.getNumberOfNodes());
        assertEquals("single-node", single.getLastResize().getTargetClusterType());
        assertEquals("InvalidParameterValue", assertThrows(AwsException.class,
                () -> service.modifyCluster("warehouse", null, null, null, null, null, null, null,
                        "multi-node")).getErrorCode());
    }

    @Test
    void snapshotCreateAndRestorePreserveAndOverrideNumberOfNodes() {
        Cluster cluster = lifecycleCluster("available");
        cluster.setNumberOfNodes(4);
        when(snapshotBackend.get("snap-4")).thenReturn(Optional.empty());
        doNothing().when(cm).takeSnapshot(eq("111111111111"), eq("warehouse"), eq("admin"), any(Path.class));

        Snapshot snapshot = service.createSnapshot("snap-4", "warehouse");
        assertEquals(4, snapshot.getNumberOfNodes());

        when(clusterBackend.get("restored-default")).thenReturn(Optional.empty());
        when(clusterBackend.get("restored-override")).thenReturn(Optional.empty());
        when(snapshotBackend.get("snap-4")).thenReturn(Optional.of(snapshot));
        when(cm.start(eq("111111111111"), anyString(), eq("admin"), eq("Secret123")))
                .thenReturn(new RedshiftContainerHandle("c-r", "restored", "localhost", 5432));

        Cluster restoredDefault = service.restoreFromClusterSnapshot("restored-default", "snap-4");
        assertEquals(4, restoredDefault.getNumberOfNodes());

        Cluster restoredOverride = service.restoreFromClusterSnapshot(
                "restored-override", "snap-4", null, "ra3.4xlarge", null, 2);
        assertEquals(2, restoredOverride.getNumberOfNodes());

        assertEquals("InvalidParameterValue", assertThrows(AwsException.class,
                () -> service.restoreFromClusterSnapshot("restored-bad", "snap-4", null, null, null, 0))
                .getErrorCode());
    }

    @Test
    void createSnapshotStoresManualRetentionAsAUserSnapshot() {
        lifecycleCluster("available");
        when(snapshotBackend.get("snap-retained")).thenReturn(Optional.empty());
        doNothing().when(cm).takeSnapshot(eq("111111111111"), eq("warehouse"), eq("admin"), any(Path.class));

        Snapshot snapshot = service.createSnapshot("snap-retained", "warehouse", 7, null);

        assertEquals(7, snapshot.getManualSnapshotRetentionPeriod());
        assertEquals("manual", snapshot.getSnapshotType());
        verify(events).recordForAccount(eq("111111111111"), anyString(),
                eq(RedshiftEventCatalog.SNAPSHOT_STARTED), eq("snap-retained"), anyString());
        verify(events, never()).recordForAccount(anyString(), anyString(),
                eq(RedshiftEventCatalog.FINAL_SNAPSHOT_STARTED), anyString(), anyString());
    }

    @Test
    void createSnapshotRejectsAManualRetentionOutsideTheRange() {
        lifecycleCluster("available");

        AwsException failure = assertThrows(AwsException.class,
                () -> service.createSnapshot("snap-bad", "warehouse", 3654, null));

        assertEquals("InvalidRetentionPeriodFault", failure.getErrorCode());
        assertEquals("ManualSnapshotRetentionPeriod must be -1 or between 1 and 3653 days.", failure.getMessage());
        verify(snapshotBackend, never()).put(anyString(), any(Snapshot.class));
        verify(cm, never()).takeSnapshot(anyString(), anyString(), anyString(), any(Path.class));
    }

    @Test
    void snapshotXmlResponsesEmitNumberOfNodesAndDefaultLegacyJson() throws Exception {
        Cluster cluster = lifecycleCluster("available");
        cluster.setNumberOfNodes(4);
        when(snapshotBackend.get("snap-4")).thenReturn(Optional.empty());
        doNothing().when(cm).takeSnapshot(eq("111111111111"), eq("warehouse"), eq("admin"), any(Path.class));

        RedshiftQueryHandler query = new RedshiftQueryHandlerBuilder()
                .service(service).regionResolver(regionResolver).build();
        MultivaluedMap<String, String> createParams = RedshiftCalls.params("SnapshotIdentifier", "snap-4");
        createParams.add("ClusterIdentifier", "warehouse");
        String createXml = RedshiftCalls.body(query.handle("CreateClusterSnapshot", createParams));
        assertTrue(createXml.contains("<NumberOfNodes>4</NumberOfNodes>"));

        Snapshot created = service.createSnapshot("snap-4-copy-check", "warehouse");
        created.setSnapshotType("automated");
        created.setSqlDump(null);
        when(snapshotBackend.get("snap-4-copy-check")).thenReturn(Optional.of(created));
        targetSnapshotIsFree("snap-4-manual");
        MultivaluedMap<String, String> copyParams = RedshiftCalls.params(
                "SourceSnapshotIdentifier", "snap-4-copy-check");
        copyParams.add("TargetSnapshotIdentifier", "snap-4-manual");
        String copyXml = RedshiftCalls.body(query.handle("CopyClusterSnapshot", copyParams));
        assertTrue(copyXml.contains("<NumberOfNodes>4</NumberOfNodes>"));

        Snapshot legacy = JacksonConfig.jsonMapper().readValue(
                "{\"snapshotIdentifier\":\"legacy-snap\",\"clusterIdentifier\":\"warehouse\","
                        + "\"status\":\"available\",\"manualSnapshotRetentionPeriod\":-1,\"port\":5439,"
                        + "\"masterUsername\":\"admin\"}",
                Snapshot.class);
        assertEquals(1, legacy.getNumberOfNodes());
        when(snapshotBackend.get("legacy-snap")).thenReturn(Optional.of(legacy));
        when(snapshotCopyBackend.get(anyString())).thenReturn(Optional.empty());
        String describeXml = RedshiftCalls.body(query.handle("DescribeClusterSnapshots",
                RedshiftCalls.params("SnapshotIdentifier", "legacy-snap")));
        assertTrue(describeXml.contains("<NumberOfNodes>1</NumberOfNodes>"));
    }

    @Test
    void snapshotCreateCopyAndRestorePreserveAndOverrideNodeType() throws Exception {
        Cluster cluster = lifecycleCluster("available");
        cluster.setNodeType("ra3.xlplus");
        when(snapshotBackend.get("snap-node")).thenReturn(Optional.empty());
        when(snapshotBackend.get("snap-node-direct")).thenReturn(Optional.empty());
        when(snapshotCopyBackend.get(anyString())).thenReturn(Optional.empty());
        doNothing().when(cm).takeSnapshot(eq("111111111111"), eq("warehouse"), eq("admin"), any(Path.class));

        RedshiftQueryHandler query = new RedshiftQueryHandlerBuilder()
                .service(service).regionResolver(regionResolver).build();
        MultivaluedMap<String, String> createParams = RedshiftCalls.params("SnapshotIdentifier", "snap-node");
        createParams.add("ClusterIdentifier", "warehouse");
        String createXml = RedshiftCalls.body(query.handle("CreateClusterSnapshot", createParams));
        assertTrue(createXml.contains("<NodeType>ra3.xlplus</NodeType>"));

        Snapshot created = service.createSnapshot("snap-node-direct", "warehouse");
        created.setSqlDump(null);
        when(snapshotBackend.get("snap-node-direct")).thenReturn(Optional.of(created));
        String describeXml = RedshiftCalls.body(query.handle("DescribeClusterSnapshots",
                RedshiftCalls.params("SnapshotIdentifier", "snap-node-direct")));
        assertTrue(describeXml.contains("<NodeType>ra3.xlplus</NodeType>"));

        created.setSnapshotType("automated");
        targetSnapshotIsFree("snap-node-copy");
        MultivaluedMap<String, String> copyParams = RedshiftCalls.params(
                "SourceSnapshotIdentifier", "snap-node-direct");
        copyParams.add("TargetSnapshotIdentifier", "snap-node-copy");
        String copyXml = RedshiftCalls.body(query.handle("CopyClusterSnapshot", copyParams));
        assertTrue(copyXml.contains("<NodeType>ra3.xlplus</NodeType>"));

        when(clusterBackend.get("restored-default")).thenReturn(Optional.empty());
        when(clusterBackend.get("restored-override")).thenReturn(Optional.empty());
        when(clusterBackend.get("restored-legacy")).thenReturn(Optional.empty());
        when(cm.start(eq("111111111111"), anyString(), eq("admin"), eq("Secret123")))
                .thenReturn(new RedshiftContainerHandle("c-r", "restored", "localhost", 5432));

        Cluster restoredDefault = service.restoreFromClusterSnapshot("restored-default", "snap-node-direct");
        assertEquals("ra3.xlplus", restoredDefault.getNodeType());

        Cluster restoredOverride = service.restoreFromClusterSnapshot(
                "restored-override", "snap-node-direct", "ra3.4xlarge");
        assertEquals("ra3.4xlarge", restoredOverride.getNodeType());

        Snapshot legacy = JacksonConfig.jsonMapper().readValue(
                "{\"snapshotIdentifier\":\"legacy-node-snap\",\"clusterIdentifier\":\"warehouse\","
                        + "\"status\":\"available\",\"manualSnapshotRetentionPeriod\":-1,\"port\":5439,"
                        + "\"masterUsername\":\"admin\"}",
                Snapshot.class);
        when(snapshotBackend.get("legacy-node-snap")).thenReturn(Optional.of(legacy));
        String legacyXml = RedshiftCalls.body(query.handle("DescribeClusterSnapshots",
                RedshiftCalls.params("SnapshotIdentifier", "legacy-node-snap")));
        assertFalse(legacyXml.contains("<NodeType>"));

        Cluster restoredLegacy = service.restoreFromClusterSnapshot("restored-legacy", "legacy-node-snap");
        assertEquals("dc2.large", restoredLegacy.getNodeType());
    }

    @Test
    void clusterResizeStateRoundTripsJsonAndDefaultsLegacyNodeCount() throws Exception {
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        Cluster cluster = lifecycleCluster("available");
        cluster.setNodeType("ra3.4xlarge");
        cluster.setNumberOfNodes(4);
        ResizeStatus resize = new ResizeStatus();
        resize.setTargetNodeType("ra3.4xlarge");
        resize.setTargetNumberOfNodes(4);
        resize.setTargetClusterType("multi-node");
        resize.setStatus("SUCCEEDED");
        resize.setResizeType("ElasticResize");
        resize.setMessage("Resize completed.");
        resize.setAllowCancelResize(false);
        resize.setDataTransferProgressPercent(100.0);
        cluster.setLastResize(resize);

        Cluster reloaded = mapper.readValue(mapper.writeValueAsString(cluster), Cluster.class);
        assertEquals(4, reloaded.getNumberOfNodes());
        ResizeStatus reloadedResize = reloaded.getLastResize();
        assertNotNull(reloadedResize);
        assertEquals("ra3.4xlarge", reloadedResize.getTargetNodeType());
        assertEquals(4, reloadedResize.getTargetNumberOfNodes());
        assertEquals("multi-node", reloadedResize.getTargetClusterType());
        assertEquals("SUCCEEDED", reloadedResize.getStatus());
        assertEquals("ElasticResize", reloadedResize.getResizeType());
        assertEquals("Resize completed.", reloadedResize.getMessage());
        assertFalse(reloadedResize.isAllowCancelResize());
        assertEquals(100.0, reloadedResize.getDataTransferProgressPercent());

        Cluster legacy = mapper.readValue(
                "{\"clusterIdentifier\":\"legacy\",\"nodeType\":\"dc2.large\",\"clusterStatus\":\"available\"}",
                Cluster.class);
        assertEquals(1, legacy.getNumberOfNodes());
        assertNull(legacy.getLastResize());
    }

    @Test
    void resizeOperationsAreScopedToClusterRegion() {
        storedCluster("analytics", "us-east-1");
        RedshiftService west = serviceIn("eu-west-1");

        assertEquals("ClusterNotFound", assertThrows(AwsException.class,
                () -> west.resizeCluster("analytics", null, "ra3.4xlarge", 2, null)).getErrorCode());
        assertEquals("ClusterNotFound", assertThrows(AwsException.class,
                () -> west.describeResize("analytics")).getErrorCode());
        assertEquals("ClusterNotFound", assertThrows(AwsException.class,
                () -> west.cancelResize("analytics")).getErrorCode());
    }

    @Test
    void describeClustersEmitsResizeInfoOnlyWhileResizeIsInProgress() {
        Cluster cluster = lifecycleCluster("resizing");
        cluster.setNodeType("dc2.large");
        cluster.setNumberOfNodes(2);
        ResizeStatus resize = new ResizeStatus();
        resize.setStatus("IN_PROGRESS");
        resize.setResizeType("ClassicResize");
        resize.setAllowCancelResize(true);
        cluster.setLastResize(resize);

        RedshiftQueryHandler query = new RedshiftQueryHandlerBuilder()
                .service(service).regionResolver(regionResolver).build();
        String inProgressXml = query.handle("DescribeClusters",
                RedshiftCalls.params("ClusterIdentifier", "warehouse")).getEntity().toString();
        assertTrue(inProgressXml.contains("<NumberOfNodes>2</NumberOfNodes>"));
        assertTrue(inProgressXml.contains("<ResizeInfo>"));
        assertTrue(inProgressXml.contains("<ResizeType>ClassicResize</ResizeType>"));
        assertTrue(inProgressXml.contains("<AllowCancelResize>true</AllowCancelResize>"));

        resize.setStatus("SUCCEEDED");
        String succeededXml = query.handle("DescribeClusters",
                RedshiftCalls.params("ClusterIdentifier", "warehouse")).getEntity().toString();
        assertFalse(succeededXml.contains("<ResizeInfo>"));
    }

    @Test
    void pauseProxyFailurePreservesDatabaseAndMarksUnavailable() {
        Cluster cluster = lifecycleCluster("available");
        doThrow(new IllegalStateException("close failed")).when(proxyManager)
                .stopProxy("111111111111:warehouse");
        assertEquals("InternalFailure", assertThrows(AwsException.class,
                () -> service.pauseCluster("warehouse")).getErrorCode());
        assertEquals("unavailable", cluster.getClusterStatus());
        assertNull(cluster.getContainerHost());
        assertEquals(0, cluster.getContainerPort());
        verify(clusterBackend).put("warehouse", cluster);
        verify(clusterBackend).flush();
        verifyNoInteractions(cm);
    }

    @Test
    void resumeRollbackStopsDatabaseEvenWhenProxyCleanupFails() {
        Cluster cluster = lifecycleCluster("paused");
        service.reserveProxyPort(7107);
        when(cm.resume("111111111111", "warehouse", "admin", "dev"))
                .thenReturn(new RedshiftContainerHandle("original", "warehouse", "backend", 5432));
        doThrow(new IllegalStateException("proxy start failed")).when(proxyManager).startProxy(
                anyString(), anyInt(), anyString(), anyInt(), anyString(), anyString(), anyString(), anyString(),
                any(), anyList(), isNull(), any());
        doThrow(new IllegalStateException("proxy close failed")).when(proxyManager)
                .stopProxy("111111111111:warehouse");

        assertThrows(AwsException.class, () -> service.resumeCluster("warehouse"));

        verify(cm).pause("111111111111", "warehouse");
        verify(cm, never()).stop(anyString(), anyString());
        assertEquals("unavailable", cluster.getClusterStatus());
        assertNull(cluster.getContainerHost());
        assertEquals(0, cluster.getContainerPort());
        assertFalse(service.reserveProxyPort(7107));
    }

    @Test
    void pollingFailureReportedAfterPauseDoesNotFailIntegration() {
        Cluster cluster = lifecycleCluster("paused");
        when(clusterBackend.getForAccount("111111111111", "warehouse")).thenReturn(Optional.of(cluster));
        Integration integration = new Integration();
        integration.setIntegrationArn("arn:aws:redshift:us-east-1:111111111111:integration:one");
        integration.setTargetClusterIdentifier("warehouse");
        integration.setStatus("active");
        when(integrationBackend.keysForAccount("111111111111")).thenReturn(Set.of("one"));
        when(integrationBackend.getForAccount("111111111111", "one")).thenReturn(Optional.of(integration));

        service.updateIntegrationRuntime("111111111111", integration.getIntegrationArn(), Map.of(), false, "database stopped");

        assertEquals("active", integration.getStatus());
        assertEquals(0, integration.getRetryCount());
        assertNull(integration.getLastError());
        verify(integrationBackend, never()).putForAccount(anyString(), anyString(), any());
        cluster.setClusterStatus("available");
        service.updateIntegrationRuntime("111111111111", integration.getIntegrationArn(), Map.of(), false, "genuine failure");
        assertEquals("failed", integration.getStatus());
        assertEquals(1, integration.getRetryCount());
        assertEquals("genuine failure", integration.getLastError());
    }

    @Test
    void idleRecoveryDoesNotRewriteHealthyIntegration() {
        Integration integration = storedIntegrationForIdleRecovery();

        service.recoverIntegrationRuntime("111111111111", integration.getIntegrationArn());
        service.recoverIntegrationRuntime("111111111111", integration.getIntegrationArn());

        verify(integrationBackend, never()).putForAccount(anyString(), anyString(), any());
        verify(integrationEvents, never()).queue(any(), any(), any(), any());
        assertEquals(Map.of("shard", "s1"), integration.getShardSequenceNumbers());
    }

    @ParameterizedTest
    @ValueSource(strings = {"status", "retryCount", "lastError"})
    void idleRecoveryPersistsOnlyChangedHealthFieldsAndKeepsCheckpoints(String field) {
        Integration integration = storedIntegrationForIdleRecovery();
        switch (field) {
            case "status" -> integration.setStatus("failed");
            case "retryCount" -> integration.setRetryCount(2);
            case "lastError" -> integration.setLastError("transient failure");
            default -> throw new IllegalArgumentException(field);
        }
        Map<String, String> checkpoints = integration.getShardSequenceNumbers();

        service.recoverIntegrationRuntime("111111111111", integration.getIntegrationArn());
        service.recoverIntegrationRuntime("111111111111", integration.getIntegrationArn());

        assertEquals("active", integration.getStatus());
        assertEquals(0, integration.getRetryCount());
        assertNull(integration.getLastError());
        assertSame(checkpoints, integration.getShardSequenceNumbers());
        assertEquals(Map.of("shard", "s1"), checkpoints);
        verify(integrationBackend).putForAccount("111111111111", "one", integration);
    }

    @Test
    void successfulBatchPersistsCheckpointEvenWhenStoredMapWasMutated() {
        Integration integration = storedIntegrationForIdleRecovery();
        integration.getShardSequenceNumbers().put("shard", "s2");

        service.updateIntegrationRuntime("111111111111", integration.getIntegrationArn(),
                integration.getShardSequenceNumbers(), true, null);

        verify(integrationBackend).putForAccount("111111111111", "one", integration);
        assertEquals(Map.of("shard", "s2"), integration.getShardSequenceNumbers());
    }

    private Integration storedIntegrationForIdleRecovery() {
        Integration integration = new Integration();
        integration.setIntegrationArn("arn:aws:redshift:us-east-1:111111111111:integration:one");
        integration.setStatus("active");
        integration.setShardSequenceNumbers(Map.of("shard", "s1"));
        when(integrationBackend.keysForAccount("111111111111")).thenReturn(Set.of("one"));
        when(integrationBackend.getForAccount("111111111111", "one")).thenReturn(Optional.of(integration));
        return integration;
    }

    @Test
    void pauseContainerFailureRestoresTheOriginalRuntime() {
        Cluster cluster = lifecycleCluster("available");
        doThrow(new IllegalStateException("stop failed")).when(cm).pause("111111111111", "warehouse");
        when(cm.resume("111111111111", "warehouse", "admin", "dev"))
                .thenReturn(new RedshiftContainerHandle("original", "warehouse", "backend", 5432));
        assertThrows(AwsException.class, () -> service.pauseCluster("warehouse"));
        assertEquals("available", cluster.getClusterStatus());
        verify(proxyManager).startProxy(anyString(), eq(7107), eq("backend"), eq(5432), anyString(),
                eq("admin"), eq("Secret123"), eq("dev"), any(), anyList(), isNull(), any());
        verify(cm, never()).stop(anyString(), anyString());
    }

    @Test
    void failedPauseRestorationRetainsDataAndMarksUnavailable() {
        Cluster cluster = lifecycleCluster("available");
        doThrow(new IllegalStateException("stop failed")).when(cm).pause("111111111111", "warehouse");
        when(cm.resume("111111111111", "warehouse", "admin", "dev"))
                .thenThrow(new IllegalStateException("restart failed"));
        assertThrows(AwsException.class, () -> service.pauseCluster("warehouse"));
        assertEquals("unavailable", cluster.getClusterStatus());
        assertNull(cluster.getContainerHost());
        assertEquals(0, cluster.getContainerPort());
        verify(cm, never()).stop(anyString(), anyString());
    }

    @Test
    void failedResumeRollbackRetainsDataAndMarksUnavailable() {
        Cluster cluster = lifecycleCluster("paused");
        service.reserveProxyPort(7107);
        when(cm.resume("111111111111", "warehouse", "admin", "dev"))
                .thenThrow(new IllegalStateException("readiness failed"));
        doThrow(new IllegalStateException("stop failed")).when(cm).pause("111111111111", "warehouse");
        assertThrows(AwsException.class, () -> service.resumeCluster("warehouse"));
        assertEquals("unavailable", cluster.getClusterStatus());
        assertFalse(service.reserveProxyPort(7107));
        verify(cm, never()).stop(anyString(), anyString());
    }

    @Test
    void pauseRejectsClustersWithAutomatedSnapshotsDisabled() {
        Cluster cluster = lifecycleCluster("available");
        cluster.setAutomatedSnapshotRetentionPeriod(0);
        assertEquals("InvalidClusterState", assertThrows(AwsException.class,
                () -> service.pauseCluster("warehouse")).getErrorCode());
        verifyNoInteractions(cm, proxyManager);
    }

    @Test
    void failedResumeKeepsDataAndCanBeRetried() {
        Cluster cluster = lifecycleCluster("paused");
        when(cm.resume("111111111111", "warehouse", "admin", "dev"))
                .thenReturn(new RedshiftContainerHandle("original", "warehouse", "backend", 5432));
        doThrow(new IllegalStateException("bind failed")).doNothing().when(proxyManager).startProxy(
                anyString(), anyInt(), anyString(), anyInt(), anyString(), anyString(), anyString(), anyString(),
                any(), anyList(), isNull(), any());
        assertThrows(AwsException.class, () -> service.resumeCluster("warehouse"));
        assertEquals("paused", cluster.getClusterStatus());
        verify(cm).pause("111111111111", "warehouse");
        verify(cm, never()).stop(anyString(), anyString());
        assertEquals("available", service.resumeCluster("warehouse").getClusterStatus());
    }

    @Test
    void startupReservesPausedPortsWithoutStartingTheirRuntime() {
        Cluster cluster = lifecycleCluster("paused");
        when(clusterBackend.scanAllAccountEntries(any())).thenReturn(List.of(
                new AccountAwareStorageBackend.AccountEntry<>("111111111111", "warehouse", cluster)));
        service.onStart(null);
        assertFalse(service.reserveProxyPort(7107));
        assertEquals("paused", cluster.getClusterStatus());
        verifyNoInteractions(cm, proxyManager);
    }

    @Test
    void deletingAPausedClusterRemovesContainerAndReleasesPort() {
        lifecycleCluster("paused");
        service.reserveProxyPort(7107);
        service.deleteCluster("warehouse");
        verify(cm).stop("111111111111", "warehouse");
        verify(clusterBackend).delete("warehouse");
        assertTrue(service.reserveProxyPort(7107));
    }

    @Test
    void pausedClusterCannotRebootOrCreateSnapshot() {
        lifecycleCluster("paused");
        assertEquals("InvalidClusterState", assertThrows(AwsException.class,
                () -> service.rebootCluster("warehouse")).getErrorCode());
        assertEquals("InvalidClusterState", assertThrows(AwsException.class,
                () -> service.createSnapshot("paused-backup", "warehouse")).getErrorCode());
        assertEquals("InvalidClusterState", assertThrows(AwsException.class,
                () -> service.modifyCluster("warehouse", null, null, "Changed123", null, null)).getErrorCode());
        verifyNoInteractions(cm);
    }

    @Test
    void aClusterIsFoundOnlyByItsOwnArnAndKeepsTheResourcePolicySetOnIt() {
        Cluster cluster = lifecycleCluster("available");
        String arn = "arn:aws:redshift:us-east-1:111111111111:cluster:warehouse";

        assertTrue(service.findClusterByArn(arn).isPresent());
        assertTrue(service.findClusterByArn(arn, "us-east-1").isPresent());
        assertTrue(service.findClusterByArn(arn, "eu-west-1").isEmpty());
        for (String other : List.of("arn:aws:redshift:us-east-1:222222222222:cluster:warehouse",
                "arn:aws:redshift:eu-west-1:111111111111:cluster:warehouse",
                "arn:aws:redshift:us-east-1:111111111111:snapshot:warehouse/nightly")) {
            assertTrue(service.findClusterByArn(other).isEmpty(), other);
        }

        service.setClusterResourcePolicy(arn, "{\"Version\":\"2012-10-17\"}");
        assertEquals("{\"Version\":\"2012-10-17\"}", cluster.getResourcePolicy());
        verify(clusterBackend).put("warehouse", cluster);
    }

    private Cluster lifecycleCluster(String status) {
        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier("warehouse");
        cluster.setMasterUsername("admin");
        cluster.setMasterPassword("Secret123");
        cluster.setClusterStatus(status);
        cluster.setProxyPort(7107);
        cluster.setContainerHost("backend");
        cluster.setContainerPort(5432);
        cluster.setEndpoint(new Endpoint("localhost", 7107));
        when(clusterBackend.get("warehouse")).thenReturn(Optional.of(cluster));
        return cluster;
    }

    /**
     * A cluster is Regional: it is listed and found only in the Region it was created in, and every call
     * naming it from another Region of the account answers ClusterNotFound.
     */
    @Test
    void aClusterIsListedAndFoundOnlyInTheRegionItWasCreatedIn() {
        Cluster cluster = storedCluster("analytics", "us-east-1");
        cluster.setTags(Map.of("team", "data"));
        when(clusterBackend.scan(any())).thenReturn(List.of(cluster));
        RedshiftService west = serviceIn("eu-west-1");

        assertEquals(List.of(cluster), service.describeClusters(null));
        assertEquals(List.of(cluster), service.describeClusters("analytics"));
        assertEquals(List.of(new RedshiftService.TaggedResource(
                        "arn:aws:redshift:us-east-1:111111111111:cluster:analytics", "cluster", "team", "data")),
                service.describeTags(null, "cluster", null, null));
        assertEquals(List.of(), west.describeClusters(null));
        assertEquals(List.of(), west.describeTags(null, "cluster", null, null));
        assertEquals(Optional.empty(), west.findClusterByArn("arn:aws:redshift:eu-west-1:111111111111:cluster:analytics"));
        for (Executable call : List.<Executable>of(
                () -> west.describeClusters("analytics"),
                () -> west.modifyCluster("analytics", null, null, null, null, List.of()),
                () -> west.modifyClusterIamRoles("analytics", List.of(), List.of()),
                () -> west.describeLoggingStatus("analytics"),
                () -> west.enableLogging("analytics", null, null, "cloudwatch", List.of("connectionlog")),
                () -> west.disableLogging("analytics"),
                () -> west.pauseCluster("analytics"),
                () -> west.resumeCluster("analytics"),
                () -> west.rebootCluster("analytics"),
                () -> west.createSnapshot("nightly", "analytics"),
                () -> west.enableSnapshotCopy("analytics", "us-west-2", null, null, null),
                () -> west.modifyClusterSnapshotSchedule("analytics", null, true),
                () -> west.createTags("arn:aws:redshift:eu-west-1:111111111111:cluster:analytics", Map.of("k", "v")),
                () -> west.deleteCluster("analytics"))) {
            assertEquals("ClusterNotFound", assertThrows(AwsException.class, call).getErrorCode());
        }
        verify(clusterBackend, never()).put(any(), any());
        verify(clusterBackend, never()).delete(any());
    }

    /**
     * Work done outside a request on a cluster's behalf learns its Region: the one it was created in, and the
     * default Region for a cluster stored before clusters kept one.
     */
    @Test
    void aClustersRegionIsTheOneItWasCreatedIn() {
        storedCluster("analytics", "eu-west-1");
        storedCluster("legacy", null);
        RedshiftService west = serviceIn("eu-west-1");

        assertEquals(Optional.of("eu-west-1"), service.clusterRegion("111111111111", "analytics"));
        assertEquals(Optional.of("us-east-1"), west.clusterRegion("111111111111", "legacy"));
        assertEquals(Optional.empty(), service.clusterRegion("111111111111", "missing"));
    }

    /**
     * A managed master password rotation refuses changes to its cluster in the cluster's Region only: from another
     * Region the cluster is not found, as for any change there, so its rotation is not seen.
     */
    @Test
    void aRotatingClusterIsNotFoundFromAnotherRegion() {
        Cluster cluster = storedCluster("managed-cluster", "us-east-1");
        cluster.setMasterPasswordSecretArn("arn:aws:secretsmanager:us-east-1:111111111111:secret:redshift-managed");
        when(clusterBackend.scanAllAccountEntries(any())).thenReturn(List.of(
                new AccountAwareStorageBackend.AccountEntry<>("111111111111", "managed-cluster", cluster)));
        RedshiftService west = serviceIn("eu-west-1");

        for (RedshiftService rotating : List.of(service, west)) {
            rotating.reserve(cluster.getMasterPasswordSecretArn(), "us-east-1");
            String expected = rotating == service ? "InvalidRequestException" : "ClusterNotFound";
            try {
                assertEquals(expected, assertThrows(AwsException.class,
                        () -> rotating.deleteCluster("managed-cluster")).getErrorCode());
                assertEquals(expected, assertThrows(AwsException.class,
                        () -> rotating.rebootCluster("managed-cluster")).getErrorCode());
            } finally {
                rotating.release(cluster.getMasterPasswordSecretArn(), "us-east-1");
            }
        }
        verify(cm, never()).stop("111111111111", "managed-cluster");
    }

    /** An available cluster stored in account 111111111111, created in {@code region}; null for none recorded. */
    private Cluster storedCluster(String identifier, String region) {
        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier(identifier);
        cluster.setClusterStatus("available");
        cluster.setSnapshotRegion(region);
        when(clusterBackend.get(identifier)).thenReturn(Optional.of(cluster));
        when(clusterBackend.getForAccount("111111111111", identifier)).thenReturn(Optional.of(cluster));
        return cluster;
    }

    /** A service whose calls run in {@code region}, the default Region staying us-east-1. */
    private RedshiftService serviceIn(String region) {
        RegionResolver resolver = spy(new RegionResolver("us-east-1", "111111111111"));
        doReturn(region).when(resolver).getRegion();
        return new RedshiftService(sf, cm, config, resolver, proxyManager, dockerHostResolver,
                credentialBroker, secretsManagerService, JacksonConfig.jsonMapper(), null, null);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void loggingDestinationRegionSurvivesStorageAndRestart(boolean refresh) throws Exception {
        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier("warehouse");
        cluster.setClusterStatus("available");
        when(clusterBackend.get("warehouse")).thenReturn(Optional.of(cluster));
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        EmulatorConfig config = mock(EmulatorConfig.class);
        RedshiftService original = new RedshiftService(sf, cm, config,
                new RegionResolver("us-west-2", "111111111111"), proxyManager, dockerHostResolver,
                credentialBroker, secretsManagerService, mapper, null, null);
        original.enableLogging("warehouse", null, null, "cloudwatch", List.of("connectionlog"));

        Cluster restored = mapper.readValue(mapper.writeValueAsBytes(cluster), Cluster.class);
        when(clusterBackend.get("warehouse")).thenReturn(Optional.of(restored));
        when(clusterBackend.scanAllAccountEntries(any())).thenReturn(List.of(
                new AccountAwareStorageBackend.AccountEntry<>("111111111111", "warehouse", restored)));
        when(cm.getContainer("111111111111", "warehouse")).thenReturn(Optional.of(
                new RedshiftContainerHandle("container", "warehouse", "localhost", 5432)));
        CloudWatchLogsService logs = mock(CloudWatchLogsService.class);
        RedshiftAuditLogPublisher publisher = new RedshiftAuditLogPublisher(logs);
        RedshiftService restarted = new RedshiftService(sf, cm, config, regionResolver,
                proxyManager, dockerHostResolver, credentialBroker, secretsManagerService, mapper, null, publisher);

        restarted.onStart(null);
        if (refresh) {
            restarted.modifyClusterIamRoles("warehouse", List.of(), List.of());
        }
        publisher.publishRegisteredConnection("111111111111", "warehouse", "dev", "alice",
                "authenticated", "192.0.2.1", 54321);

        verify(logs).putLogEventsForAccount(eq("111111111111"),
                eq("/aws/redshift/cluster/warehouse/connectionlog"), eq("warehouse"), anyList(), eq("us-west-2"));
        verify(logs, never()).createLogGroupForAccount(anyString(), anyString(), any(), anyMap(), eq("us-east-1"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void activityParameterUpdatesStayWithinTheCallingAccountAndRegion(boolean reset) {
        ClusterParameterGroup group = new ClusterParameterGroup("shared", "redshift-1.0", "audit");
        when(parameterGroupBackend.get(regionalKey("shared"))).thenReturn(Optional.of(group));
        Cluster owned = new Cluster();
        owned.setClusterIdentifier("owned");
        owned.setClusterParameterGroupName("shared");
        owned.setUserActivityLoggingEnabled(reset);
        Cluster foreign = new Cluster();
        foreign.setClusterIdentifier("foreign");
        foreign.setClusterParameterGroupName("shared");
        foreign.setUserActivityLoggingEnabled(reset);
        // A cluster of another Region uses that Region's group of the same name.
        Cluster otherRegion = new Cluster();
        otherRegion.setClusterIdentifier("west");
        otherRegion.setClusterParameterGroupName("shared");
        otherRegion.setSnapshotRegion("eu-west-1");
        otherRegion.setUserActivityLoggingEnabled(reset);
        when(clusterBackend.scanAllAccountEntries(any())).thenReturn(List.of(
                new AccountAwareStorageBackend.AccountEntry<>("111111111111", "owned", owned),
                new AccountAwareStorageBackend.AccountEntry<>("222222222222", "foreign", foreign),
                new AccountAwareStorageBackend.AccountEntry<>("111111111111", "west", otherRegion)));
        when(clusterBackend.scan(any())).thenReturn(List.of(owned, otherRegion));

        if (reset) {
            service.resetClusterParameterGroup("shared", true, List.of());
        } else {
            service.modifyClusterParameterGroup("shared", List.of(new Parameter("enable_user_activity_logging", "true")));
        }

        assertEquals(!reset, owned.isUserActivityLoggingEnabled());
        assertEquals(reset, foreign.isUserActivityLoggingEnabled());
        assertEquals(reset, otherRegion.isUserActivityLoggingEnabled());
        verify(clusterBackend, never()).putForAccount(eq("222222222222"), anyString(), any());
        verify(clusterBackend, never()).putForAccount(anyString(), eq("west"), any());
    }

    /**
     * A snapshot schedule is in use only by the clusters of its Region: a cluster of another Region using a
     * schedule of the same name is not one of its clusters and does not keep it from being deleted.
     */
    @Test
    void aSnapshotScheduleIsInUseOnlyByTheClustersOfItsRegion() {
        Cluster west = storedCluster("west", "eu-west-1");
        west.setSnapshotScheduleIdentifier("nightly");
        when(clusterBackend.scan(any())).thenReturn(List.of(west));
        SnapshotSchedule schedule = new SnapshotSchedule("nightly", null, List.of("rate(12 hours)"));
        when(snapshotScheduleBackend.get(regionalKey("nightly"))).thenReturn(Optional.of(schedule));
        when(snapshotScheduleBackend.get(RedshiftService.regionalKey("eu-west-1", "nightly")))
                .thenReturn(Optional.of(schedule));
        RedshiftService westService = serviceIn("eu-west-1");

        assertEquals(List.of("west"), westService.clustersUsingSnapshotSchedule("nightly"));
        assertEquals(List.of(), service.clustersUsingSnapshotSchedule("nightly"));
        assertEquals("InvalidClusterSnapshotScheduleState", assertThrows(AwsException.class,
                () -> westService.deleteSnapshotSchedule("nightly")).getErrorCode());
        service.deleteSnapshotSchedule("nightly");
        verify(snapshotScheduleBackend).delete(regionalKey("nightly"));
        verify(snapshotScheduleBackend, never()).delete(RedshiftService.regionalKey("eu-west-1", "nightly"));
    }

    /** The default parameter group, which is answered for without being stored, can't be deleted, as on Redshift. */
    @Test
    void theDefaultParameterGroupIsNotDeleted() {
        AwsException refused = assertThrows(AwsException.class,
                () -> service.deleteClusterParameterGroup("default.redshift-1.0"));

        assertEquals("InvalidParameterValue", refused.getErrorCode());
        assertEquals("The Cluster Parameter Group cannot be deleted: default.redshift-1.0", refused.getMessage());
        assertEquals(400, refused.getHttpStatus());
        verify(parameterGroupBackend, never()).delete(any());
    }

    /**
     * A parameter group a cluster of its Region uses is not deleted, with Redshift's fault; a cluster of another
     * Region, which uses that Region's group of the same name, doesn't keep it.
     */
    @Test
    void aParameterGroupAClusterOfItsRegionUsesIsNotDeleted() {
        Cluster west = storedCluster("west", "eu-west-1");
        west.setClusterParameterGroupName("etl");
        when(clusterBackend.scan(any())).thenReturn(List.of(west));
        ClusterParameterGroup group = new ClusterParameterGroup("etl", "redshift-1.0", "etl");
        when(parameterGroupBackend.get(regionalKey("etl"))).thenReturn(Optional.of(group));
        when(parameterGroupBackend.get(RedshiftService.regionalKey("eu-west-1", "etl"))).thenReturn(Optional.of(group));
        RedshiftService westService = serviceIn("eu-west-1");

        AwsException refused = assertThrows(AwsException.class, () -> westService.deleteClusterParameterGroup("etl"));
        assertEquals("InvalidClusterParameterGroupState", refused.getErrorCode());
        assertEquals("One or more Clusters are still members of this parameter group etl, so the group cannot be deleted",
                refused.getMessage());
        assertEquals(400, refused.getHttpStatus());
        verify(parameterGroupBackend, never()).delete(RedshiftService.regionalKey("eu-west-1", "etl"));

        service.deleteClusterParameterGroup("etl");
        verify(parameterGroupBackend).delete(regionalKey("etl"));
    }

    /**
     * A subnet group a cluster of its Region uses is not deleted, with Redshift's fault naming one such cluster; a
     * cluster of another Region doesn't keep it.
     */
    @Test
    void aSubnetGroupAClusterOfItsRegionUsesIsNotDeleted() {
        Cluster second = storedCluster("west-b", "eu-west-1");
        second.setClusterSubnetGroupName("private");
        Cluster first = storedCluster("west-a", "eu-west-1");
        first.setClusterSubnetGroupName("private");
        when(clusterBackend.scan(any())).thenReturn(List.of(second, first));
        ClusterSubnetGroup group = new ClusterSubnetGroup("private", "d", "vpc-1", List.of("subnet-1"));
        when(subnetGroupBackend.get(regionalKey("private"))).thenReturn(Optional.of(group));
        when(subnetGroupBackend.get(RedshiftService.regionalKey("eu-west-1", "private"))).thenReturn(Optional.of(group));
        RedshiftService westService = serviceIn("eu-west-1");

        AwsException refused = assertThrows(AwsException.class, () -> westService.deleteClusterSubnetGroup("private"));
        assertEquals("InvalidClusterSubnetGroupStateFault", refused.getErrorCode());
        assertEquals("Cannot delete the subnet group 'private' because at least one Cluster: west-a is still using it.",
                refused.getMessage());
        assertEquals(400, refused.getHttpStatus());
        verify(subnetGroupBackend, never()).delete(RedshiftService.regionalKey("eu-west-1", "private"));

        service.deleteClusterSubnetGroup("private");
        verify(subnetGroupBackend).delete(regionalKey("private"));
    }

    @Test
    void recoveryProxyFailureDoesNotDestructivelyStopAnAdoptedContainer() {
        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier("survivor");
        cluster.setMasterUsername("admin");
        cluster.setMasterPassword("Secret123");
        cluster.setClusterStatus("available");
        cluster.setProxyPort(7107);
        when(clusterBackend.scanAllAccountEntries(any())).thenReturn(List.of(
                new AccountAwareStorageBackend.AccountEntry<>("111111111111", "survivor", cluster)));
        when(cm.adoptOrStart("111111111111", "survivor", "admin", "Secret123"))
                .thenReturn(new RedshiftContainerHandle("surviving-container", "survivor", "localhost", 5432));
        doThrow(new IllegalStateException("proxy bind failed")).when(proxyManager).startProxy(
                anyString(), anyInt(), anyString(), anyInt(), anyString(), anyString(), anyString(), anyString(),
                any(), anyList(), isNull(), any());

        service.onStart(null);

        assertEquals("unavailable", cluster.getClusterStatus());
        verify(cm, never()).stop("111111111111", "survivor");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rebootTeardownFailureKeepsDumpAndMarksClusterFailed(boolean proxyFailure) throws Exception {
        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier("partial-stop");
        cluster.setMasterUsername("admin");
        cluster.setMasterPassword("Secret123");
        cluster.setClusterStatus("available");
        cluster.setProxyPort(7107);
        when(clusterBackend.get("partial-stop")).thenReturn(Optional.of(cluster));
        AtomicReference<Path> dump = new AtomicReference<>();
        doAnswer(invocation -> {
            Path path = invocation.getArgument(3, Path.class);
            Files.writeString(path, "preserved database");
            dump.set(path);
            return null;
        }).when(cm).takeSnapshot(eq("111111111111"), eq("partial-stop"), eq("admin"), any(Path.class));
        if (proxyFailure) {
            doThrow(new IllegalStateException("proxy stop failed"))
                    .when(proxyManager).stopProxy("111111111111:partial-stop");
        } else {
            doThrow(new IllegalStateException("log close failed after container removal"))
                    .when(cm).stop("111111111111", "partial-stop");
        }
        try {
            assertThrows(AwsException.class, () -> service.rebootCluster("partial-stop"));
            assertTrue(Files.exists(dump.get()), "The pre-reboot dump must survive partial teardown");
            assertEquals("preserved database", Files.readString(dump.get()));
            assertEquals("failed", cluster.getClusterStatus());
            if (proxyFailure) {
                verify(cm, never()).stop(anyString(), anyString());
            } else {
                verify(cm, atLeastOnce()).stop("111111111111", "partial-stop");
            }
        } finally {
            if (dump.get() != null) {
                Files.deleteIfExists(dump.get());
            }
        }
    }


    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void slowSnapshotDoesNotBlockOtherClusterMutation(boolean finalSnapshot) throws Exception {
        finalSnapshotCluster();
        Cluster other = new Cluster();
        other.setClusterIdentifier("other-cluster");
        when(clusterBackend.get("other-cluster")).thenReturn(Optional.of(other));
        CountDownLatch dumping = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(invocation -> {
            dumping.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
            return null;
        }).when(cm).takeSnapshot(eq("111111111111"), eq("final-cluster"), eq("admin"), any(Path.class));
        try (ExecutorService callers = Executors.newFixedThreadPool(2)) {
            Future<?> snapshot = callers.submit(() -> {
                if (finalSnapshot) {
                    finalSnapshotDelete("FinalClusterSnapshotIdentifier", "final-backup");
                } else {
                    service.createSnapshot("final-backup", "final-cluster");
                }
            });
            try {
                assertTrue(dumping.await(2, TimeUnit.SECONDS));
                Future<Cluster> mutation = callers.submit(() -> service.modifyCluster("other-cluster", "ra3.large",
                        null, null, null, null));
                assertEquals("ra3.large", mutation.get(1, TimeUnit.SECONDS).getNodeType());
            } finally {
                release.countDown();
                snapshot.get(3, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    void snapshotFlushFailureKeepsCommittedDump() throws Exception {
        finalSnapshotCluster();
        AtomicReference<Path> dump = new AtomicReference<>();
        doAnswer(invocation -> {
            Path path = invocation.getArgument(3, Path.class);
            Files.writeString(path, "committed backup");
            dump.set(path);
            return null;
        }).when(cm).takeSnapshot(eq("111111111111"), eq("final-cluster"), eq("admin"), any(Path.class));
        doThrow(new IllegalStateException("flush failed")).when(snapshotBackend).flush();
        try {
            assertThrows(AwsException.class,
                    () -> finalSnapshotDelete("FinalClusterSnapshotIdentifier", "final-backup"));
            verify(snapshotBackend).putAllAtomically(anyMap());
            assertEquals("committed backup", Files.readString(dump.get()));
            verify(cm, never()).stop(anyString(), anyString());
        } finally {
            if (dump.get() != null) {
                Files.deleteIfExists(dump.get());
            }
        }
    }

    @Test
    void snapshotKeepsSameClusterMutationSerializedWithoutHoldingServiceMonitor() throws Exception {
        finalSnapshotCluster();
        CountDownLatch dumping = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch attemptingMutation = new CountDownLatch(1);
        doAnswer(invocation -> {
            dumping.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
            return null;
        }).when(cm).takeSnapshot(anyString(), anyString(), anyString(), any(Path.class));
        try (ExecutorService callers = Executors.newFixedThreadPool(2)) {
            Future<Snapshot> snapshot = callers.submit(() -> service.createSnapshot("backup", "final-cluster"));
            try {
                assertTrue(dumping.await(2, TimeUnit.SECONDS));
                Future<Cluster> mutation = callers.submit(() -> {
                    attemptingMutation.countDown();
                    return service.modifyCluster("final-cluster", "ra3.large", null, null, null, null);
                });
                assertTrue(attemptingMutation.await(2, TimeUnit.SECONDS));
                assertThrows(TimeoutException.class, () -> mutation.get(150, TimeUnit.MILLISECONDS));
                release.countDown();
                assertNotNull(snapshot.get(2, TimeUnit.SECONDS));
                assertEquals("ra3.large", mutation.get(2, TimeUnit.SECONDS).getNodeType());
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void concurrentSnapshotsOnDifferentClustersCannotOverwriteTheSameBackup() throws Exception {
        Cluster source = finalSnapshotCluster();
        when(clusterBackend.get("other-cluster")).thenReturn(Optional.of(source));
        Map<String, Snapshot> committed = new ConcurrentHashMap<>();
        when(snapshotBackend.get(anyString())).thenAnswer(invocation -> Optional.ofNullable(committed.get(invocation.getArgument(0))));
        doAnswer(invocation -> {
            committed.putAll(invocation.getArgument(0));
            return null;
        }).when(snapshotBackend).putAllAtomically(anyMap());
        CountDownLatch dumping = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch attempting = new CountDownLatch(1);
        doAnswer(invocation -> {
            dumping.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
            return null;
        }).when(cm).takeSnapshot(anyString(), anyString(), anyString(), any(Path.class));
        try (ExecutorService callers = Executors.newFixedThreadPool(2)) {
            Future<Snapshot> first = callers.submit(() -> service.createSnapshot("backup", "final-cluster"));
            try {
                assertTrue(dumping.await(2, TimeUnit.SECONDS));
                Future<AwsException> second = callers.submit(() -> {
                    attempting.countDown();
                    return assertThrows(AwsException.class, () -> service.createSnapshot("backup", "other-cluster"));
                });
                assertTrue(attempting.await(2, TimeUnit.SECONDS));
                assertThrows(TimeoutException.class, () -> second.get(150, TimeUnit.MILLISECONDS));
                release.countDown();
                assertEquals("final-cluster", first.get(2, TimeUnit.SECONDS).getClusterIdentifier());
                assertEquals("ClusterSnapshotAlreadyExists", second.get(2, TimeUnit.SECONDS).getErrorCode());
                verify(cm, times(1)).takeSnapshot(anyString(), anyString(), anyString(), any(Path.class));
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void deleteWithFinalSnapshotCommitsBackupBeforeStoppingCluster() {
        Cluster cluster = finalSnapshotCluster();
        finalSnapshotDelete("FinalClusterSnapshotIdentifier", "final-backup",
                "FinalClusterSnapshotRetentionPeriod", "7");

        ArgumentCaptor<Map<String, Snapshot>> committed = ArgumentCaptor.captor();
        InOrder order = inOrder(cm, snapshotBackend, proxyManager, clusterBackend);
        order.verify(cm).takeSnapshot(eq("111111111111"), eq("final-cluster"), eq("admin"), any(Path.class));
        order.verify(snapshotBackend).putAllAtomically(committed.capture());
        order.verify(snapshotBackend).flush();
        order.verify(proxyManager).stopProxy("111111111111:final-cluster");
        order.verify(cm).stop("111111111111", "final-cluster");
        order.verify(clusterBackend).delete("final-cluster");
        Snapshot snapshot = committed.getValue().get("final-backup");
        assertEquals("final-cluster", snapshot.getClusterIdentifier());
        assertEquals("secret-pw", snapshot.getMasterPassword());
        assertEquals(7, snapshot.getManualSnapshotRetentionPeriod());
        assertEquals("deleting", cluster.getClusterStatus());
    }

    @Test
    void deleteDefaultsToRequiringFinalSnapshotName() {
        finalSnapshotCluster();
        AwsException failure = assertThrows(AwsException.class, () -> finalSnapshotDelete());
        assertEquals("InvalidParameterCombination", failure.getErrorCode());
        verifyNoInteractions(cm, proxyManager);
        verify(clusterBackend, never()).delete(anyString());
    }

    @Test
    void finalSnapshotDefaultsToIndefiniteRetentionAndSurvivesTeardownFailure() {
        Cluster cluster = finalSnapshotCluster();
        doThrow(new IllegalStateException("proxy busy")).when(proxyManager).stopProxy(anyString());
        assertThrows(AwsException.class,
                () -> finalSnapshotDelete("FinalClusterSnapshotIdentifier", "final-backup"));
        ArgumentCaptor<Map<String, Snapshot>> committed = ArgumentCaptor.captor();
        verify(snapshotBackend).putAllAtomically(committed.capture());
        assertEquals(-1, committed.getValue().get("final-backup").getManualSnapshotRetentionPeriod());
        verify(snapshotBackend, never()).delete(anyString());
        verify(cm, never()).stop(anyString(), anyString());
        assertEquals("available", cluster.getClusterStatus());
    }

    @ParameterizedTest
    @ValueSource(strings = {"../escape", "bad--name", "bad-", "1bad", " "})
    void deleteRejectsMalformedFinalSnapshotName(String name) {
        finalSnapshotCluster();
        assertThrows(AwsException.class, () -> finalSnapshotDelete("FinalClusterSnapshotIdentifier", name));
        verifyNoInteractions(cm, proxyManager);
        verify(clusterBackend, never()).delete(anyString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-2", "3654"})
    void deleteRejectsInvalidRetentionBeforeDumpOrTeardown(String retention) {
        finalSnapshotCluster();
        AwsException failure = assertThrows(AwsException.class, () -> finalSnapshotDelete(
                "FinalClusterSnapshotIdentifier", "final-backup", "FinalClusterSnapshotRetentionPeriod", retention));
        assertEquals("InvalidRetentionPeriodFault", failure.getErrorCode());
        verifyNoInteractions(cm, proxyManager);
        verify(clusterBackend, never()).delete(anyString());
    }

    @Test
    void deleteRejectsSkipWithFinalSnapshotName() {
        finalSnapshotCluster();
        AwsException failure = assertThrows(AwsException.class, () -> finalSnapshotDelete(
                "SkipFinalClusterSnapshot", "true", "FinalClusterSnapshotIdentifier", "final-backup"));
        assertEquals("InvalidParameterCombination", failure.getErrorCode());
        verifyNoInteractions(cm, proxyManager);
    }

    @Test
    void deleteRejectsMalformedSkipAndRetention() {
        finalSnapshotCluster();
        for (String[] option : List.of(new String[]{"SkipFinalClusterSnapshot", "yes"},
                new String[]{"FinalClusterSnapshotRetentionPeriod", "abc"},
                new String[]{"FinalClusterSnapshotRetentionPeriod", "2147483648"})) {
            AwsException failure = assertThrows(AwsException.class, () -> finalSnapshotDelete(option));
            assertEquals("InvalidParameterValue", failure.getErrorCode());
        }
        verifyNoInteractions(cm, proxyManager);
    }

    @Test
    void deleteKeepsClusterWhenDumpFails() {
        Cluster cluster = finalSnapshotCluster();
        doThrow(new AwsException("InternalFailure", "dump failed", 500)).when(cm)
                .takeSnapshot(eq("111111111111"), eq("final-cluster"), eq("admin"), any(Path.class));
        assertThrows(AwsException.class,
                () -> finalSnapshotDelete("FinalClusterSnapshotIdentifier", "final-backup"));
        verifyNoInteractions(proxyManager);
        verify(cm, never()).stop(anyString(), anyString());
        verify(clusterBackend, never()).delete(anyString());
        assertEquals("available", cluster.getClusterStatus());
    }

    @Test
    void deleteKeepsClusterWhenSnapshotCommitFails() {
        Cluster cluster = finalSnapshotCluster();
        doThrow(new IllegalStateException("storage failed")).when(snapshotBackend).putAllAtomically(anyMap());
        assertThrows(RuntimeException.class,
                () -> finalSnapshotDelete("FinalClusterSnapshotIdentifier", "final-backup"));
        verifyNoInteractions(proxyManager);
        verify(cm, never()).stop(anyString(), anyString());
        verify(clusterBackend, never()).delete(anyString());
        assertEquals("available", cluster.getClusterStatus());
    }

    @Test
    void deleteRejectsDuplicateBackupAndUnavailableCluster() {
        Cluster cluster = finalSnapshotCluster();
        when(snapshotBackend.get("existing-backup")).thenReturn(Optional.of(new Snapshot()));
        AwsException duplicate = assertThrows(AwsException.class,
                () -> finalSnapshotDelete("FinalClusterSnapshotIdentifier", "existing-backup"));
        assertEquals("ClusterSnapshotAlreadyExists", duplicate.getErrorCode());
        cluster.setClusterStatus("unavailable");
        AwsException unavailable = assertThrows(AwsException.class,
                () -> finalSnapshotDelete("FinalClusterSnapshotIdentifier", "final-backup"));
        assertEquals("InvalidClusterState", unavailable.getErrorCode());
        verifyNoInteractions(cm, proxyManager);
    }

    private Cluster finalSnapshotCluster() {
        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier("final-cluster");
        cluster.setClusterStatus("available");
        cluster.setMasterUsername("admin");
        cluster.setMasterPassword("secret-pw");
        when(clusterBackend.get("final-cluster")).thenReturn(Optional.of(cluster));
        return cluster;
    }

    private void finalSnapshotDelete(String... options) {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("ClusterIdentifier", "final-cluster");
        for (int index = 0; index < options.length; index += 2) {
            params.putSingle(options[index], options[index + 1]);
        }
        RedshiftQueryHandler query = new RedshiftQueryHandlerBuilder().service(service)
                .credentialBroker(credentialBroker).regionResolver(regionResolver).build();
        query.handle("DeleteCluster", params);
    }

    @Test
    void blankDefaultRoleCreatesWithoutDefaultAndClearsExistingDefault() {
        String role = "arn:aws:iam::111111111111:role/copy";
        when(cm.start(anyString(), anyString(), anyString(), anyString()))
                .thenReturn(new RedshiftContainerHandle("container", "cluster", "localhost", 5432));
        for (String blank : List.of("", " \t")) {
            String identifier = blank.isEmpty() ? "empty-default" : "whitespace-default";
            Cluster cluster = service.createCluster(identifier, "dc2.large", "admin", "pw",
                    null, List.of(), List.of(role), blank);
            assertNull(cluster.getDefaultIamRoleArn());
            when(clusterBackend.get(identifier)).thenReturn(Optional.of(cluster));

            service.modifyClusterIamRoles(identifier, List.of(), List.of(), role);
            service.modifyClusterIamRoles(identifier, List.of(), List.of());
            assertEquals(role, cluster.getDefaultIamRoleArn());

            service.modifyClusterIamRoles(identifier, List.of(), List.of(), blank);
            assertNull(cluster.getDefaultIamRoleArn());
            assertEquals(List.of(role), cluster.getIamRoleArns());
            verify(proxyManager).updateIamRoles("111111111111:" + identifier, List.of(role), null);
        }
    }

    @Test
    void modifyDefaultIamRoleValidatesBeforeMutatingAndClearsWhenRemoved() throws Exception {
        String first = "arn:aws:iam::111111111111:role/first";
        String second = "arn:aws:iam::111111111111:role/second";
        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier("c1");
        cluster.setIamRoleArns(List.of(first));
        when(clusterBackend.get("c1")).thenReturn(Optional.of(cluster));

        service.modifyClusterIamRoles("c1", List.of(), List.of(), first);
        assertEquals(first, cluster.getDefaultIamRoleArn());
        verify(proxyManager).updateIamRoles("111111111111:c1", List.of(first), first);

        AwsException missing = assertThrows(AwsException.class,
                () -> service.modifyClusterIamRoles("c1", List.of(), List.of(first), second));
        assertEquals("InvalidParameterValue", missing.getErrorCode());
        assertEquals(List.of(first), cluster.getIamRoleArns());
        assertEquals(first, cluster.getDefaultIamRoleArn());

        service.modifyClusterIamRoles("c1", List.of(second), List.of(), second);
        assertEquals(second, cluster.getDefaultIamRoleArn());
        service.modifyClusterIamRoles("c1", List.of(), List.of(first));
        assertEquals(second, cluster.getDefaultIamRoleArn());

        ObjectMapper mapper = JacksonConfig.jsonMapper();
        Cluster restored = mapper.readValue(mapper.writeValueAsBytes(cluster), Cluster.class);
        assertEquals(second, restored.getDefaultIamRoleArn());
        assertEquals(List.of(second), restored.getIamRoleArns());

        service.modifyClusterIamRoles("c1", List.of(), List.of(second));
        assertNull(cluster.getDefaultIamRoleArn());
        verify(proxyManager).updateIamRoles("111111111111:c1", List.of(), null);
    }

    @Test
    void createClusterRejectsUnassociatedOrMalformedDefaultRoleBeforeStartingContainer() {
        String role = "arn:aws:iam::111111111111:role/copy";
        assertThrows(AwsException.class, () -> service.createCluster("c1", "dc2.large", "admin", "pw",
                null, List.of(), List.of(), role));
        assertThrows(AwsException.class, () -> service.createCluster("c1", "dc2.large", "admin", "pw",
                null, List.of(), List.of("invalid"), "invalid"));
        verifyNoInteractions(cm);
        verify(clusterBackend, never()).put(any(), any());
    }

    @Test
    void createClusterAnswersADockerRejectionWithANonRetryableCapacityError() {
        when(cm.start("111111111111", "c1", "admin", "pw")).thenThrow(new ContainerRejectedException(
                new DockerException("authorization denied by plugin: --mounts is not allowed", 403)));

        AwsException ex = assertThrows(AwsException.class, () -> service.createCluster("c1", "dc2.large",
                "admin", "pw", null, List.of(), List.of(), null));

        assertEquals("InsufficientClusterCapacity", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
        assertTrue(ex.getMessage().contains("--mounts is not allowed"));
    }

    @Test
    void createClusterStoresDefaultRoleAndConfiguresProxy() {
        String role = "arn:aws:iam::111111111111:role/copy";
        when(cm.start("111111111111", "c1", "admin", "pw"))
                .thenReturn(new RedshiftContainerHandle("container", "c1", "localhost", 5432));
        Cluster cluster = service.createCluster("c1", "dc2.large", "admin", "pw",
                null, List.of(), List.of(role), role);
        assertEquals(role, cluster.getDefaultIamRoleArn());
        verify(proxyManager).startProxy(eq("111111111111:c1"), anyInt(), eq("localhost"), eq(5432),
                anyString(), eq("admin"), eq("pw"), eq("dev"), any(), eq(List.of(role)), eq(role), any());
        verify(clusterBackend, atLeastOnce()).flush();
    }

    @Test
    void createClusterPersistsTags() {
        Map<String, String> tags = new LinkedHashMap<>();
        tags.put("env", "dev");
        tags.put("team", "platform");
        when(cm.start("111111111111", "c1", "admin", "pw"))
                .thenReturn(new RedshiftContainerHandle("container", "c1", "localhost", 5432));

        Cluster cluster = service.createCluster("c1", "dc2.large", "admin", "pw",
                null, List.of(), List.of(), null, null, tags);

        assertEquals(tags, cluster.getTags());
        verify(clusterBackend, atLeastOnce()).flush();
    }

    @Test
    void createClusterWithManagedMasterPasswordPersistsTags() {
        Map<String, String> tags = Map.of("env", "prod");
        Secret secret = new Secret();
        secret.setArn("arn:aws:secretsmanager:us-east-1:111111111111:secret:redshift/c1-abc");
        when(cm.start(eq("111111111111"), eq("c1"), eq("admin"), anyString()))
                .thenReturn(new RedshiftContainerHandle("container", "c1", "localhost", 5432));
        when(secretsManagerService.createSecret(anyString(), anyString(), isNull(), anyString(), isNull(),
                anyList(), eq("redshift"), eq("us-east-1"))).thenReturn(secret);

        Cluster cluster = service.createClusterWithManagedMasterPassword("c1", "dc2.large", "admin",
                null, List.of(), List.of(), null, "us-east-1", null, null, tags);

        assertEquals(tags, cluster.getTags());
        verify(clusterBackend, atLeastOnce()).flush();
    }

    @Test
    void createClusterRejectsInvalidTagsBeforeStartingContainer() {
        Map<String, String> blankKey = Map.of(" ", "v");
        assertEquals("InvalidTagFault", assertThrows(AwsException.class,
                () -> service.createCluster("c1", "dc2.large", "admin", "pw",
                        null, List.of(), List.of(), null, null, blankKey)).getErrorCode());

        Map<String, String> reservedKey = Map.of("AWS:stack", "v");
        assertEquals("InvalidTagFault", assertThrows(AwsException.class,
                () -> service.createCluster("c1", "dc2.large", "admin", "pw",
                        null, List.of(), List.of(), null, null, reservedKey)).getErrorCode());

        Map<String, String> nullKey = new HashMap<>();
        nullKey.put(null, "v");
        assertEquals("InvalidTagFault", assertThrows(AwsException.class,
                () -> service.createCluster("c1", "dc2.large", "admin", "pw",
                        null, List.of(), List.of(), null, null, nullKey)).getErrorCode());

        Map<String, String> nullValue = new HashMap<>();
        nullValue.put("k", null);
        assertEquals("InvalidTagFault", assertThrows(AwsException.class,
                () -> service.createClusterWithManagedMasterPassword("c1", "dc2.large", "admin",
                        null, List.of(), List.of(), null, "us-east-1", null, null, nullValue)).getErrorCode());

        Map<String, String> longKey = Map.of("k".repeat(129), "v");
        assertEquals("InvalidTagFault", assertThrows(AwsException.class,
                () -> service.createCluster("c1", "dc2.large", "admin", "pw",
                        null, List.of(), List.of(), null, null, longKey)).getErrorCode());

        Map<String, String> longValue = Map.of("k", "v".repeat(257));
        assertEquals("InvalidTagFault", assertThrows(AwsException.class,
                () -> service.createClusterWithManagedMasterPassword("c1", "dc2.large", "admin",
                        null, List.of(), List.of(), null, "us-east-1", null, null, longValue)).getErrorCode());

        Map<String, String> tooMany = new LinkedHashMap<>();
        for (int i = 0; i < 51; i++) {
            tooMany.put("k" + i, "v" + i);
        }
        assertEquals("TagLimitExceededFault", assertThrows(AwsException.class,
                () -> service.createCluster("c1", "dc2.large", "admin", "pw",
                        null, List.of(), List.of(), null, null, tooMany)).getErrorCode());

        verifyNoInteractions(cm);
    }

    @Test
    void createClusterPassesNodeTypeToContainerManager() {
        when(cm.start("111111111111", "c-ra3", "admin", "pw"))
                .thenReturn(new RedshiftContainerHandle("c-ra3", "c-ra3", "localhost", 5432));
        service.createCluster("c-ra3", "ra3.xlplus", "admin", "pw",
                null, List.of(), List.of(), null);
        verify(cm).start("111111111111", "c-ra3", "admin", "pw", "dev", "ra3.xlplus");
    }

    /** The key the four Regional stores keep {@code name} under in us-east-1, the fixture's Region. */
    private static String regionalKey(String name) {
        return RedshiftService.regionalKey("us-east-1", name);
    }

    private StorageFactory sf;
    private AccountAwareStorageBackend<Cluster> clusterBackend;
    private AccountAwareStorageBackend<Snapshot> snapshotBackend;
    private AccountAwareStorageBackend<String> snapshotDumpBackend;
    private AccountAwareStorageBackend<ClusterParameterGroup> parameterGroupBackend;
    private AccountAwareStorageBackend<ClusterSubnetGroup> subnetGroupBackend;
    private AccountAwareStorageBackend<SnapshotCopyGrant> snapshotCopyGrantBackend;
    private AccountAwareStorageBackend<Snapshot> snapshotCopyBackend;
    private AccountAwareStorageBackend<SnapshotSchedule> snapshotScheduleBackend;
    private AccountAwareStorageBackend<Integration> integrationBackend;
    private RedshiftContainerManager cm;
    private RegionResolver regionResolver;
    private RedshiftProxyManager proxyManager;
    private DockerHostResolver dockerHostResolver;
    private RedshiftCredentialBroker credentialBroker;
    private SecretsManagerService secretsManagerService;
    private RedshiftEventService events;
    private final Set<String> existingStreams = new HashSet<>();
    private RedshiftIntegrationEventPublisher integrationEvents;
    private DynamoDbTableAccess zeroEtlTables;
    private RedshiftServerlessService zeroEtlServerless;
    private EmulatorConfig config;
    private S3Service zeroEtlS3;
    private RedshiftS3AutoCopyConsumer autoCopyConsumer;
    private RedshiftService service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        sf = mock(StorageFactory.class);
        clusterBackend = mock(AccountAwareStorageBackend.class);
        snapshotBackend = mock(AccountAwareStorageBackend.class);
        snapshotDumpBackend = mock(AccountAwareStorageBackend.class);
        parameterGroupBackend = mock(AccountAwareStorageBackend.class);
        subnetGroupBackend = mock(AccountAwareStorageBackend.class);
        snapshotCopyGrantBackend = mock(AccountAwareStorageBackend.class);
        snapshotCopyBackend = mock(AccountAwareStorageBackend.class);
        snapshotScheduleBackend = mock(AccountAwareStorageBackend.class);
        integrationBackend = mock(AccountAwareStorageBackend.class);
        cm = mock(RedshiftContainerManager.class);
        when(cm.start(any(), any(), any(), any(), any(), any())).thenAnswer(inv ->
                cm.start(inv.getArgument(0), inv.getArgument(1), inv.getArgument(2), inv.getArgument(3)));
        when(cm.adoptOrStart(any(), any(), any(), any(), any(), any())).thenAnswer(inv ->
                cm.adoptOrStart(inv.getArgument(0), inv.getArgument(1), inv.getArgument(2), inv.getArgument(3)));
        proxyManager = mock(RedshiftProxyManager.class);
        dockerHostResolver = mock(DockerHostResolver.class);
        when(dockerHostResolver.resolve()).thenReturn("localhost");

        config = mock(EmulatorConfig.class);
        EmulatorConfig.StorageConfig storageConfig = mock(EmulatorConfig.StorageConfig.class);
        when(config.storage()).thenReturn(storageConfig);
        when(storageConfig.persistentPath()).thenReturn("target/test-data");

        EmulatorConfig.ServicesConfig servicesConfig =
                mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.RedshiftServiceConfig redshiftConfig =
                mock(EmulatorConfig.RedshiftServiceConfig.class);
        when(config.services()).thenReturn(servicesConfig);
        when(servicesConfig.redshift()).thenReturn(redshiftConfig);
        when(redshiftConfig.proxyBasePort()).thenReturn(7100);
        when(redshiftConfig.proxyMaxPort()).thenReturn(7199);
        when(redshiftConfig.endpointHost()).thenReturn(Optional.empty());

        when(sf.<Cluster>create(eq("redshift"), eq("redshift-clusters.json"), any())).thenReturn(clusterBackend);
        when(sf.<Snapshot>create(eq("redshift"), eq("redshift-snapshots.json"), any())).thenReturn(snapshotBackend);
        when(sf.<ClusterParameterGroup>create(eq("redshift"), eq("redshift-parameter-groups.json"), any())).thenReturn(parameterGroupBackend);
        when(sf.<ClusterSubnetGroup>create(eq("redshift"), eq("redshift-subnet-groups.json"), any())).thenReturn(subnetGroupBackend);
        when(sf.<SnapshotCopyGrant>create(eq("redshift"), eq("redshift-snapshot-copy-grants.json"), any())).thenReturn(snapshotCopyGrantBackend);
        when(sf.<Snapshot>create(eq("redshift"), eq("redshift-snapshot-copies.json"), any())).thenReturn(snapshotCopyBackend);
        when(sf.<Integration>create(eq("redshift"), eq("redshift-integrations.json"), any())).thenReturn(integrationBackend);
        when(sf.<SnapshotSchedule>create(eq("redshift"), eq("redshift-snapshot-schedules.json"), any())).thenReturn(snapshotScheduleBackend);
        when(clusterBackend.accountId()).thenReturn("111111111111");
        when(integrationBackend.accountId()).thenReturn("111111111111");

        regionResolver = new RegionResolver("us-east-1", "111111111111");

        credentialBroker = new RedshiftCredentialBroker();
        secretsManagerService = mock(SecretsManagerService.class);
        events = mock(RedshiftEventService.class);
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        // Answers DescribeStream the way the native handler does: it throws for an unknown stream.
        DynamoDbOperations streams = call -> {
            String streamArn = call.body().path("StreamArn").asString();
            if (!existingStreams.contains(streamArn)) {
                throw new AwsException("ResourceNotFoundException", "Stream not found: " + streamArn, 400);
            }
            return new DynamoDbOperations.Reply(200, mapper.readTree("{\"StreamDescription\":{\"Shards\":[]}}"),
                    Map.of());
        };

        integrationEvents = mock(RedshiftIntegrationEventPublisher.class);
        DynamoDbFacade zeroEtlDynamoDb = mock(DynamoDbFacade.class);
        zeroEtlTables = mock(DynamoDbTableAccess.class);
        when(zeroEtlDynamoDb.tables()).thenReturn(zeroEtlTables);
        zeroEtlServerless = mock(RedshiftServerlessService.class);
        zeroEtlS3 = mock(S3Service.class);
        when(zeroEtlS3.ownsBucket(any())).thenReturn(true);
        autoCopyConsumer = mock(RedshiftS3AutoCopyConsumer.class);
        service = new RedshiftService(sf, cm, config, regionResolver, proxyManager, dockerHostResolver,
                credentialBroker, secretsManagerService, mapper,
                new DynamoDbApiStreamReader(streams, CheckpointLifetime.PROCESS), null, events, integrationEvents,
                new RedshiftZeroEtlEndpoints(zeroEtlDynamoDb, zeroEtlServerless, zeroEtlS3, regionResolver),
                autoCopyConsumer);
    }

    private static final String ORDERS_TABLE_ARN = "arn:aws:dynamodb:us-east-1:111111111111:table/orders";
    private static final String NAMESPACE_ARN = "arn:aws:redshift-serverless:us-east-1:111111111111:namespace/"
            + "8f3e0b52-6c1a-4f0e-9d7b-2a4c5e6f7a8b";

    @Test
    void createsAnIntegrationFromATableToAServerlessNamespaceAsAwsTakesThem() {
        TableDefinition table = new TableDefinition();
        table.setTableName("orders");
        table.setTableArn(ORDERS_TABLE_ARN);
        table.setStreamArn(ORDERS_TABLE_ARN + "/stream/2026-09-18T00:00:00.000");
        when(zeroEtlTables.describeTable(any(), eq("orders"))).thenReturn(table);
        when(zeroEtlServerless.findNamespaceByArn(NAMESPACE_ARN, "us-east-1")).thenReturn(Optional.of(new Namespace()));
        when(integrationBackend.scan(any())).thenReturn(List.of());

        Integration integration = service.createIntegration("orders-to-warehouse", ORDERS_TABLE_ARN, NAMESPACE_ARN,
                null, null, Map.of(), Map.of(), "us-east-1");

        assertEquals(ORDERS_TABLE_ARN, integration.getSourceArn());
        assertEquals(NAMESPACE_ARN, integration.getTargetArn());
        assertEquals(table.getStreamArn(), integration.getSourceStreamArn());
        assertNull(integration.getTargetClusterIdentifier());
        assertEquals("syncing", integration.getStatus());
        verify(integrationBackend).put(any(), eq(integration));
    }

    @Test
    void aTableThatNeverHadAStreamIsAcceptedAsTheSource() {
        TableDefinition table = new TableDefinition();
        table.setTableName("orders");
        table.setTableArn(ORDERS_TABLE_ARN);
        when(zeroEtlTables.describeTable(any(), eq("orders"))).thenReturn(table);
        when(zeroEtlServerless.findNamespaceByArn(NAMESPACE_ARN, "us-east-1")).thenReturn(Optional.of(new Namespace()));
        when(integrationBackend.scan(any())).thenReturn(List.of());

        Integration integration = service.createIntegration("orders-to-warehouse", ORDERS_TABLE_ARN, NAMESPACE_ARN,
                null, null, Map.of(), Map.of(), "us-east-1");

        assertNull(integration.getSourceStreamArn());
    }

    @Test
    void aTableArnOfAnotherAccountOrWithASuffixIsNotTheCallersSameNamedTable() {
        TableDefinition table = new TableDefinition();
        table.setTableName("orders");
        table.setTableArn(ORDERS_TABLE_ARN);
        when(zeroEtlTables.describeTable(any(), eq("orders"))).thenReturn(table);

        for (String sourceArn : List.of("arn:aws:dynamodb:us-east-1:222222222222:table/orders",
                ORDERS_TABLE_ARN + "/bogus")) {
            AwsException error = assertThrows(AwsException.class, () -> service.createIntegration(
                    "orders-to-warehouse", sourceArn, NAMESPACE_ARN, null, null, Map.of(), Map.of(), "us-east-1"));

            assertEquals("IntegrationSourceNotFoundFault", error.getErrorCode(), sourceArn);
            assertEquals(404, error.getHttpStatus());
        }
        verify(integrationBackend, never()).put(any(), any());
    }

    @Test
    void aMissingSourceTableIsIntegrationSourceNotFound() {
        when(zeroEtlTables.describeTable(any(), eq("orders"))).thenThrow(
                new AwsException("ResourceNotFoundException", "Requested resource not found", 400));

        AwsException error = assertThrows(AwsException.class, () -> service.createIntegration(
                "orders-to-warehouse", ORDERS_TABLE_ARN, NAMESPACE_ARN, null, null, Map.of(), Map.of(), "us-east-1"));

        assertEquals("IntegrationSourceNotFoundFault", error.getErrorCode());
        assertEquals("The specified integration source can't be found.", error.getMessage());
        assertEquals(404, error.getHttpStatus());
        verify(integrationBackend, never()).put(any(), any());
    }

    @Test
    void aMissingTargetNamespaceIsIntegrationTargetNotFound() {
        TableDefinition table = new TableDefinition();
        table.setTableName("orders");
        table.setTableArn(ORDERS_TABLE_ARN);
        when(zeroEtlTables.describeTable(any(), eq("orders"))).thenReturn(table);
        when(zeroEtlServerless.findNamespaceByArn(NAMESPACE_ARN, "us-east-1")).thenReturn(Optional.empty());

        AwsException error = assertThrows(AwsException.class, () -> service.createIntegration(
                "orders-to-warehouse", ORDERS_TABLE_ARN, NAMESPACE_ARN, null, null, Map.of(), Map.of(), "us-east-1"));

        assertEquals("IntegrationTargetNotFoundFault", error.getErrorCode());
        assertEquals("The specified integration target can't be found.", error.getMessage());
        assertEquals(404, error.getHttpStatus());
        verify(integrationBackend, never()).put(any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "arn:aws:redshift-serverless:us-east-1:111111111111:workgroup/8f3e0b52-6c1a-4f0e-9d7b-2a4c5e6f7a8b",
            "arn:aws:s3:::warehouse-bucket"})
    void aTargetThatIsNeitherANamespaceNorAClusterIsRefused(String targetArn) {
        TableDefinition table = new TableDefinition();
        table.setTableName("orders");
        table.setTableArn(ORDERS_TABLE_ARN);
        when(zeroEtlTables.describeTable(any(), eq("orders"))).thenReturn(table);

        AwsException error = assertThrows(AwsException.class, () -> service.createIntegration(
                "orders-to-warehouse", ORDERS_TABLE_ARN, targetArn, null, null, Map.of(), Map.of(), "us-east-1"));

        assertEquals("InvalidParameterValue", error.getErrorCode());
        assertEquals("TargetArn must identify a Redshift Serverless namespace or a provisioned Redshift cluster.",
                error.getMessage());
    }

    private static final String INTEGRATION_ARN_PREFIX = "arn:aws:redshift:us-east-1:111111111111:integration:";

    @Test
    void modifyIntegrationChangesOnlyTheMembersTheRequestCarries() {
        Integration integration = storedIntegration("one", "orders");
        integration.setDescription("first");
        when(integrationBackend.scan(any())).thenReturn(List.of(integration));

        Integration renamed = service.modifyIntegration(integration.getIntegrationArn(), "orders-v2", null);
        assertEquals("orders-v2", renamed.getIntegrationName());
        assertEquals("first", renamed.getDescription());

        Integration described = service.modifyIntegration(integration.getIntegrationArn(), null, "second");
        assertEquals("orders-v2", described.getIntegrationName());
        assertEquals("second", described.getDescription());
        assertEquals("active", described.getStatus());
        verify(integrationBackend, times(2)).put("one", integration);
    }

    @Test
    void modifyIntegrationRefusesANameAnotherIntegrationHoldsButNotItsOwn() {
        Integration orders = storedIntegration("one", "orders");
        Integration lake = storedIntegration("two", "lake");
        when(integrationBackend.scan(any())).thenReturn(List.of(orders, lake));

        AwsException taken = assertThrows(AwsException.class,
                () -> service.modifyIntegration(orders.getIntegrationArn(), "lake", null));

        assertEquals("IntegrationAlreadyExistsFault", taken.getErrorCode());
        assertEquals(400, taken.getHttpStatus());
        assertEquals("orders", orders.getIntegrationName());
        assertEquals("orders", service.modifyIntegration(orders.getIntegrationArn(), "orders", null)
                .getIntegrationName());
    }

    @Test
    void modifyIntegrationChecksItsMembersAndItsArn() {
        Integration orders = storedIntegration("one", "orders");
        String arn = orders.getIntegrationArn();
        RedshiftService west = serviceIn("eu-west-1");

        for (Executable call : List.<Executable>of(
                () -> service.modifyIntegration(null, "renamed", null),
                () -> service.modifyIntegration(arn, "", null),
                () -> service.modifyIntegration(arn, "1-leading-digit", null),
                () -> service.modifyIntegration(arn, "a".repeat(64), null),
                () -> service.modifyIntegration(arn, null, "d".repeat(1001)))) {
            assertEquals("InvalidParameterValue", assertThrows(AwsException.class, call).getErrorCode());
        }
        for (Executable call : List.<Executable>of(
                () -> service.modifyIntegration(INTEGRATION_ARN_PREFIX + "missing", "renamed", null),
                () -> west.modifyIntegration(arn, "renamed", null))) {
            AwsException missing = assertThrows(AwsException.class, call);
            assertEquals("IntegrationNotFoundFault", missing.getErrorCode());
            assertEquals(404, missing.getHttpStatus());
        }
        assertEquals("orders", orders.getIntegrationName());
        verify(integrationBackend, never()).put(any(), any());
    }

    @Test
    void anIntegrationIsTaggedUntaggedAndListedByItsArn() {
        Integration orders = storedIntegration("one", "orders");
        String arn = orders.getIntegrationArn();
        when(integrationBackend.scan(any())).thenReturn(List.of(orders));

        service.createTags(arn, Map.of("env", "dev", "team", "data"));
        service.deleteTags(arn, List.of("team"));

        assertEquals(Map.of("env", "dev"), service.listTagsForResource(arn));
        assertEquals(List.of(new RedshiftService.TaggedResource(arn, "integration", "env", "dev")),
                service.describeTags(null, "integration", null, null));
        assertEquals(List.of(new RedshiftService.TaggedResource(arn, "integration", "env", "dev")),
                service.describeTags(arn, null, null, null));
        AwsException missing = assertThrows(AwsException.class,
                () -> service.createTags(INTEGRATION_ARN_PREFIX + "missing", Map.of("k", "v")));
        assertEquals("ResourceNotFoundFault", missing.getErrorCode());
        assertEquals(404, missing.getHttpStatus());
    }

    /** An active integration stored under {@code id}, which is also the id its ARN ends in. */
    private Integration storedIntegration(String id, String name) {
        Integration integration = new Integration();
        integration.setIntegrationArn(INTEGRATION_ARN_PREFIX + id);
        integration.setIntegrationName(name);
        integration.setStatus("active");
        Set<String> keys = new HashSet<>(integrationBackend.keys());
        keys.add(id);
        when(integrationBackend.keys()).thenReturn(keys);
        when(integrationBackend.get(id)).thenReturn(Optional.of(integration));
        return integration;
    }

    private static final String BUCKET_ARN = "arn:aws:s3:::lake-bucket";

    @ParameterizedTest
    @ValueSource(strings = {"us-gov-west-1", "cn-north-1"})
    void anS3EventIntegrationAcceptsTheBucketsRegionalPartition(String region) {
        String partition = AwsRegions.partitionFor(region);
        String sourceArn = AwsArnUtils.Arn.global(partition, "s3", "", "lake-bucket").toString();
        String targetArn = AwsArnUtils.Arn.of("redshift-serverless", region, "111111111111", "namespace/test")
                .toString();
        when(zeroEtlS3.getBucketRegion("lake-bucket")).thenReturn(region);
        when(zeroEtlServerless.findNamespaceByArn(targetArn, region)).thenReturn(Optional.of(new Namespace()));
        when(integrationBackend.scan(any())).thenReturn(List.of());

        Integration integration = service.createIntegration("partition-source", sourceArn, targetArn,
                null, null, Map.of(), Map.of(), region);

        assertEquals(sourceArn, integration.getSourceArn());
        assertEquals(partition, AwsArnUtils.parse(integration.getIntegrationArn()).partition());
    }

    @Test
    void anS3EventIntegrationRefusesAnotherAccountsBucket() {
        when(zeroEtlS3.ownsBucket("lake-bucket")).thenReturn(false);
        when(zeroEtlS3.getBucketRegion("lake-bucket")).thenReturn("us-east-1");

        AwsException error = assertThrows(AwsException.class,
                () -> createS3Integration("foreign-bucket", BUCKET_ARN));

        assertEquals("IntegrationSourceNotFoundFault", error.getErrorCode());
        assertEquals(404, error.getHttpStatus());
        verify(integrationBackend, never()).put(any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "arn:aws:s3:us-east-1::lake-bucket",
            "arn:aws:s3::111111111111:lake-bucket",
            "arn:aws:s3:us-east-1:111111111111:lake-bucket",
            "arn:aws-cn:s3:::lake-bucket"
    })
    void anS3EventIntegrationRefusesAlternateArnsForAnIntegratedBucket(String sourceArn) {
        when(zeroEtlS3.getBucketRegion("lake-bucket")).thenReturn("us-east-1");
        Integration existing = new Integration();
        existing.setIntegrationName("first");
        existing.setSourceType("s3-event-notifications");
        existing.setSourceArn(BUCKET_ARN);
        existing.setTargetArn(NAMESPACE_ARN);
        when(integrationBackend.scan(any())).thenReturn(List.of(existing));

        AwsException error = assertThrows(AwsException.class,
                () -> createS3Integration("alternate-source", sourceArn));

        assertEquals("InvalidParameterValue", error.getErrorCode());
        verify(integrationBackend, never()).put(any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "arn:aws:redshift:us-east-1:222222222222:cluster:warehouse",
            "arn:aws:redshift:eu-west-1:111111111111:cluster:warehouse",
            "arn:aws-cn:redshift:us-east-1:111111111111:cluster:warehouse"
    })
    void anS3EventIntegrationRefusesForgedClusterTargetArns(String targetArn) {
        lifecycleCluster("available");
        when(zeroEtlS3.getBucketRegion("lake-bucket")).thenReturn("us-east-1");
        when(integrationBackend.scan(any())).thenReturn(List.of());

        AwsException error = assertThrows(AwsException.class, () -> service.createIntegration(
                "forged-target", BUCKET_ARN, targetArn, null, null, Map.of(), Map.of(), "us-east-1"));

        assertEquals("IntegrationTargetNotFoundFault", error.getErrorCode());
        verify(integrationBackend, never()).put(any(), any());
    }

    @Test
    void anS3EventIntegrationAcceptsTheLocalClustersExactArn() {
        lifecycleCluster("available");
        when(zeroEtlS3.getBucketRegion("lake-bucket")).thenReturn("us-east-1");
        when(integrationBackend.scan(any())).thenReturn(List.of());
        String targetArn = "arn:aws:redshift:us-east-1:111111111111:cluster:warehouse";

        Integration integration = service.createIntegration("local-target", BUCKET_ARN, targetArn,
                null, null, Map.of(), Map.of(), "us-east-1");

        assertEquals(targetArn, integration.getTargetArn());
        assertEquals("warehouse", integration.getTargetClusterIdentifier());
    }

    @Test
    void aBucketWithNoStoredRegionCanJoinAnIntegrationInTheDefaultRegion() {
        when(zeroEtlS3.getBucketRegion("lake-bucket")).thenReturn(null);
        when(integrationBackend.scan(any())).thenReturn(List.of());

        assertEquals(BUCKET_ARN, createS3Integration("default-region", BUCKET_ARN).getSourceArn());
    }

    @Test
    void aBucketWithNoStoredRegionCannotJoinAnIntegrationOutsideTheDefaultRegion() {
        when(zeroEtlS3.getBucketRegion("lake-bucket")).thenReturn(null);
        when(integrationBackend.scan(any())).thenReturn(List.of());
        when(zeroEtlServerless.findNamespaceByArn(NAMESPACE_ARN, "us-east-1"))
                .thenReturn(Optional.of(new Namespace()));

        AwsException error = assertThrows(AwsException.class, () -> service.createIntegration(
                "wrong-default-region", BUCKET_ARN, NAMESPACE_ARN, null, null, Map.of(), Map.of(), "eu-west-1"));

        assertEquals("InvalidParameterValue", error.getErrorCode());
        assertTrue(error.getMessage().contains("same Region"));
        verify(integrationBackend, never()).put(any(), any());
    }

    @Test
    void aBucketWithNoStoredRegionUsesTheConfiguredDefaultRegionWhenNotUsEastOne() {
        RegionResolver euResolver = new RegionResolver("eu-west-1", "111111111111");
        RedshiftZeroEtlEndpoints endpoints = new RedshiftZeroEtlEndpoints(null, zeroEtlServerless, zeroEtlS3, euResolver);
        when(zeroEtlS3.getBucketRegion("lake-bucket")).thenReturn(null);

        assertEquals("eu-west-1", endpoints.sourceBucketRegion("111111111111", "eu-west-1", "lake-bucket"));
    }

    private Integration createS3Integration(String name, String sourceArn) {
        when(zeroEtlServerless.findNamespaceByArn(NAMESPACE_ARN, "us-east-1")).thenReturn(Optional.of(new Namespace()));
        return service.createIntegration(name, sourceArn, NAMESPACE_ARN, null, null, Map.of(), Map.of(), "us-east-1");
    }

    /**
     * An integration is in the Region its ARN names: another Region of the account neither lists, describes nor
     * deletes it, and may give its name to an integration of its own.
     */
    @Test
    void anIntegrationIsListedDescribedAndDeletedOnlyInItsRegion() {
        Integration stored = new Integration();
        stored.setIntegrationArn("arn:aws:redshift:eu-west-1:111111111111:integration:one");
        stored.setIntegrationName("lake-to-warehouse");
        when(integrationBackend.scan(any())).thenReturn(List.of(stored));
        when(integrationBackend.keys()).thenReturn(Set.of("one"));
        when(integrationBackend.get("one")).thenReturn(Optional.of(stored));
        RedshiftService west = serviceIn("eu-west-1");

        assertEquals(List.of(stored), west.describeIntegrations(null, null, null, null).integrations());
        assertEquals(List.of(), service.describeIntegrations(null, null, null, null).integrations());
        for (Executable call : List.<Executable>of(
                () -> service.describeIntegrations(stored.getIntegrationArn(), null, null, null),
                () -> service.deleteIntegration(stored.getIntegrationArn()))) {
            assertEquals("IntegrationNotFoundFault", assertThrows(AwsException.class, call).getErrorCode());
        }
        verify(integrationBackend, never()).delete(any());

        when(zeroEtlS3.getBucketRegion("lake-bucket")).thenReturn("us-east-1");
        Integration created = createS3Integration("lake-to-warehouse", BUCKET_ARN);
        assertEquals("lake-to-warehouse", created.getIntegrationName());
    }

    @Test
    void createsAnS3EventIntegrationThatReplicatesNothing() {
        when(zeroEtlS3.getBucketRegion("lake-bucket")).thenReturn("us-east-1");
        when(integrationBackend.scan(any())).thenReturn(List.of());

        Integration integration = createS3Integration("lake-to-warehouse", BUCKET_ARN);

        assertEquals("s3-event-notifications", integration.getSourceType());
        assertEquals(BUCKET_ARN, integration.getSourceArn());
        assertEquals("active", integration.getStatus());
        assertNull(integration.getSourceStreamArn());
        assertNull(integration.getLandingTableName());
        assertFalse(integration.isPollingEnabled());
        verify(integrationBackend).put(any(), eq(integration));
        verify(integrationEvents, never()).queue(any(), any(), any(), any());
    }

    @Test
    void anS3EventIntegrationSourceThatIsNotAnExistingBucketIsRefused() {
        when(zeroEtlS3.getBucketRegion("lake-bucket"))
                .thenThrow(new AwsException("NoSuchBucket", "The specified bucket does not exist.", 404));
        when(integrationBackend.scan(any())).thenReturn(List.of());

        AwsException error = assertThrows(AwsException.class, () -> createS3Integration("lake-to-warehouse", BUCKET_ARN));

        assertEquals("IntegrationSourceNotFoundFault", error.getErrorCode());
    }

    @Test
    void anS3EventIntegrationRefusesABucketWithAPeriodOrAnObjectKey() {
        when(integrationBackend.scan(any())).thenReturn(List.of());

        AwsException period = assertThrows(AwsException.class,
                () -> createS3Integration("lake-to-warehouse", "arn:aws:s3:::lake.bucket"));
        AwsException key = assertThrows(AwsException.class,
                () -> createS3Integration("lake-to-warehouse", BUCKET_ARN + "/folder"));

        assertEquals("InvalidParameterValue", period.getErrorCode());
        assertTrue(period.getMessage().contains("period"));
        assertEquals("InvalidParameterValue", key.getErrorCode());
        assertTrue(key.getMessage().contains("Amazon S3 bucket"));
    }

    @Test
    void anS3EventIntegrationRefusesABucketOfAnotherRegion() {
        when(zeroEtlS3.getBucketRegion("lake-bucket")).thenReturn("eu-west-1");
        when(integrationBackend.scan(any())).thenReturn(List.of());

        AwsException error = assertThrows(AwsException.class, () -> createS3Integration("lake-to-warehouse", BUCKET_ARN));

        assertEquals("InvalidParameterValue", error.getErrorCode());
        assertTrue(error.getMessage().contains("same Region"));
    }

    @Test
    void anS3EventIntegrationRefusesABucketFromAnotherPartition() {
        when(integrationBackend.scan(any())).thenReturn(List.of());

        AwsException error = assertThrows(AwsException.class,
                () -> createS3Integration("foreign-partition", "arn:aws-cn:s3:::lake-bucket"));

        assertEquals("InvalidParameterValue", error.getErrorCode());
        assertTrue(error.getMessage().contains("Amazon S3 bucket"));
    }

    @Test
    void aBucketJoinsATargetOnlyOnce() {
        when(zeroEtlS3.getBucketRegion("lake-bucket")).thenReturn("us-east-1");
        Integration existing = new Integration();
        existing.setIntegrationName("first");
        existing.setSourceType("s3-event-notifications");
        existing.setSourceArn(BUCKET_ARN);
        existing.setTargetArn(NAMESPACE_ARN);
        when(integrationBackend.scan(any())).thenReturn(List.of(existing));

        AwsException error = assertThrows(AwsException.class, () -> createS3Integration("second", BUCKET_ARN));

        assertEquals("IntegrationConflictOperationFault", error.getErrorCode());
    }

    @Test
    void aTargetTakesAtMostFiftyS3EventIntegrations() {
        when(zeroEtlS3.getBucketRegion(any())).thenReturn("us-east-1");
        List<Integration> existing = new ArrayList<>();
        for (int index = 0; index < 50; index++) {
            Integration integration = new Integration();
            integration.setIntegrationName("existing-" + index);
            integration.setSourceType("s3-event-notifications");
            integration.setSourceArn("arn:aws:s3:::bucket-" + index);
            integration.setTargetArn(NAMESPACE_ARN);
            existing.add(integration);
        }
        when(integrationBackend.scan(any())).thenReturn(existing);

        AwsException error = assertThrows(AwsException.class, () -> createS3Integration("one-more", BUCKET_ARN));

        assertEquals("IntegrationQuotaExceededFault", error.getErrorCode());
    }

    @Test
    void deletingAnS3EventIntegrationReportsNoZeroEtlEvents() {
        Integration stored = new Integration();
        stored.setIntegrationArn("arn:aws:redshift:us-east-1:111111111111:integration:s3-one");
        stored.setSourceType("s3-event-notifications");
        when(integrationBackend.keys()).thenReturn(Set.of("s3-one"));
        when(integrationBackend.get("s3-one")).thenReturn(Optional.of(stored));

        service.deleteIntegration(stored.getIntegrationArn());

        verify(integrationBackend).delete("s3-one");
        verify(integrationEvents, never()).queue(any(), any(), any(), any());
    }

    @Test
    void deletingAnS3IntegrationDisablesJobsBeforeRemovingItsMetadata() {
        Integration stored = new Integration();
        stored.setIntegrationArn("arn:aws:redshift:us-east-1:111111111111:integration:s3-one");
        stored.setSourceType("s3-event-notifications");
        when(integrationBackend.keys()).thenReturn(Set.of("s3-one"));
        when(integrationBackend.get("s3-one")).thenReturn(Optional.of(stored));
        doThrow(new AwsException("InvalidClusterState", "Paused", 400)).when(autoCopyConsumer).disable(stored);

        assertThrows(AwsException.class, () -> service.deleteIntegration(stored.getIntegrationArn()));
        verify(integrationBackend, never()).delete(any());
        clearInvocations(autoCopyConsumer, integrationBackend);
        doNothing().when(autoCopyConsumer).disable(stored);
        service.deleteIntegration(stored.getIntegrationArn());
        InOrder order = inOrder(autoCopyConsumer, integrationBackend);
        order.verify(autoCopyConsumer).disable(stored);
        order.verify(integrationBackend).delete("s3-one");
    }

    @Test
    void sourceTypesFilterMatchesTheSourceTypeOfAnS3EventIntegration() {
        Integration stored = new Integration();
        stored.setIntegrationArn("arn:aws:redshift:us-east-1:111111111111:integration:s3-one");
        stored.setSourceType("s3-event-notifications");
        stored.setSourceArn(BUCKET_ARN);
        when(integrationBackend.scan(any())).thenReturn(List.of(stored));

        RedshiftService.IntegrationPage page = service.describeIntegrations(null, null, null,
                List.of(new RedshiftService.IntegrationFilter("source-types", List.of("s3-event-notifications"))));

        assertEquals(1, page.integrations().size());
    }

    @Test
    void describeIntegrationsRejectsMaxRecordsOutsideTheRange() {
        for (int outOfRange : new int[] {19, 101}) {
            AwsException refused = assertThrows(AwsException.class,
                    () -> service.describeIntegrations(null, outOfRange, null, null));

            assertEquals("InvalidParameterValue", refused.getErrorCode());
            assertEquals("MaxRecords must be between 20 and 100.", refused.getMessage());
        }
    }

    @Test
    void createIntegrationQueuesSynchronizingAndPublishesAfterTheChange() {
        String streamArn = "arn:aws:dynamodb:us-east-1:111111111111:table/orders/stream/2026-09-18T00:00:00.000";
        existingStreams.add(streamArn);
        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier("warehouse");
        when(clusterBackend.get("warehouse")).thenReturn(Optional.of(cluster));
        when(integrationBackend.scan(any())).thenReturn(List.of());

        Integration integration = service.createIntegration("orders-to-warehouse", streamArn,
                "arn:aws:redshift:us-east-1:111111111111:cluster:warehouse", null, null, Map.of(), Map.of(),
                "us-east-1");

        InOrder order = inOrder(integrationEvents);
        order.verify(integrationEvents).queue(eq(RedshiftIntegrationEventPublisher.IntegrationEvent.SYNCHRONIZING),
                eq(integration), eq("us-east-1"), any());
        order.verify(integrationEvents).publishQueued();
    }

    @Test
    void integrationStatusChangesQueueTheMatchingEventOnce() {
        String integrationArn = "arn:aws:redshift:us-east-1:111111111111:integration:one";
        Integration integration = new Integration();
        integration.setIntegrationArn(integrationArn);
        integration.setStatus("syncing");
        when(integrationBackend.keysForAccount("111111111111")).thenReturn(Set.of("one"));
        when(integrationBackend.getForAccount("111111111111", "one")).thenReturn(Optional.of(integration));

        service.updateIntegrationBackfillProgress("111111111111", integrationArn, null, true);
        service.updateIntegrationBackfillProgress("111111111111", integrationArn, null, true);
        service.updateIntegrationRuntime("111111111111", integrationArn, Map.of(), false, "boom");
        service.updateIntegrationRuntime("111111111111", integrationArn, Map.of(), false, "boom");
        service.updateIntegrationRuntime("111111111111", integrationArn, Map.of(), true, null);

        InOrder order = inOrder(integrationEvents);
        order.verify(integrationEvents).queue(eq(RedshiftIntegrationEventPublisher.IntegrationEvent.CREATED_ACTIVE),
                eq(integration), eq("us-east-1"), any());
        order.verify(integrationEvents).queue(eq(RedshiftIntegrationEventPublisher.IntegrationEvent.FAILED),
                eq(integration), eq("us-east-1"), any());
        order.verify(integrationEvents).queue(eq(RedshiftIntegrationEventPublisher.IntegrationEvent.ACTIVE),
                eq(integration), eq("us-east-1"), any());
        verify(integrationEvents, times(3)).queue(any(), any(), any(), any());
    }

    @Test
    void backfillCompletionQueuesActiveAndAFurtherBatchQueuesNothing() {
        String integrationArn = "arn:aws:redshift:us-east-1:111111111111:integration:one";
        Integration integration = new Integration();
        integration.setIntegrationArn(integrationArn);
        integration.setStatus("syncing");
        when(integrationBackend.keysForAccount("111111111111")).thenReturn(Set.of("one"));
        when(integrationBackend.getForAccount("111111111111", "one")).thenReturn(Optional.of(integration));

        service.updateIntegrationBackfillProgress("111111111111", integrationArn, "{\"id\":{\"S\":\"1\"}}", false);
        verify(integrationEvents, never()).queue(any(), any(), any(), any());

        service.updateIntegrationBackfillProgress("111111111111", integrationArn, null, true);
        verify(integrationEvents).queue(eq(RedshiftIntegrationEventPublisher.IntegrationEvent.CREATED_ACTIVE),
                eq(integration), eq("us-east-1"), any());
    }

    @Test
    void backfillCompletionAfterFailureStillQueuesCreatedActive() {
        String integrationArn = "arn:aws:redshift:us-east-1:111111111111:integration:one";
        Integration integration = new Integration();
        integration.setIntegrationArn(integrationArn);
        integration.setStatus("syncing");
        when(integrationBackend.keysForAccount("111111111111")).thenReturn(Set.of("one"));
        when(integrationBackend.getForAccount("111111111111", "one")).thenReturn(Optional.of(integration));

        service.updateIntegrationRuntime("111111111111", integrationArn, Map.of(), false, "boom");
        assertEquals("failed", integration.getStatus());

        service.updateIntegrationBackfillProgress("111111111111", integrationArn, null, true);

        InOrder order = inOrder(integrationEvents);
        order.verify(integrationEvents).queue(eq(RedshiftIntegrationEventPublisher.IntegrationEvent.FAILED),
                eq(integration), eq("us-east-1"), any());
        order.verify(integrationEvents).queue(eq(RedshiftIntegrationEventPublisher.IntegrationEvent.CREATED_ACTIVE),
                eq(integration), eq("us-east-1"), any());
        verify(integrationEvents, never()).queue(eq(RedshiftIntegrationEventPublisher.IntegrationEvent.ACTIVE),
                any(), any(), any());
    }

    @Test
    void deleteIntegrationQueuesDeletionStartThenEnd() {
        String integrationArn = "arn:aws:redshift:us-east-1:111111111111:integration:one";
        Integration integration = new Integration();
        integration.setIntegrationArn(integrationArn);
        when(integrationBackend.keys()).thenReturn(Set.of("one"));
        when(integrationBackend.get("one")).thenReturn(Optional.of(integration));

        service.deleteIntegration(integrationArn);

        InOrder order = inOrder(integrationEvents);
        order.verify(integrationEvents).queue(
                eq(RedshiftIntegrationEventPublisher.IntegrationEvent.DELETION_INITIATED), eq(integration),
                eq("us-east-1"), any());
        order.verify(integrationEvents).queue(eq(RedshiftIntegrationEventPublisher.IntegrationEvent.DELETED),
                eq(integration), eq("us-east-1"), any());
        order.verify(integrationEvents).publishQueued();
    }

    @Test
    void successfulClusterOperationsRecordTheirLifecycleEvents() {
        when(cm.start(any(), any(), any(), any()))
                .thenReturn(new RedshiftContainerHandle("container", "event-cluster", "localhost", 5432));
        Cluster cluster = service.createCluster("event-cluster", "dc2.large", "admin", "password123");
        when(clusterBackend.get("event-cluster")).thenReturn(Optional.of(cluster));

        when(parameterGroupBackend.get(regionalKey("custom-pg")))
                .thenReturn(Optional.of(new ClusterParameterGroup("custom-pg", "redshift-1.0", "custom pg")));
        service.modifyCluster("event-cluster", null, null, "changedPassword123", "custom-pg", List.of("sg-new"));
        service.rebootCluster("event-cluster");
        service.deleteCluster("event-cluster");

        InOrder recorded = inOrder(events);
        recorded.verify(events).record(eq(RedshiftEventCatalog.CLUSTER_CREATED), eq("event-cluster"), anyString());
        recorded.verify(events).record(eq(RedshiftEventCatalog.ADMIN_CREDENTIALS_UPDATED), eq("event-cluster"), anyString());
        recorded.verify(events).record(eq(RedshiftEventCatalog.CLUSTER_PARAMETER_GROUP_CHANGED), eq("event-cluster"), anyString());
        recorded.verify(events).record(eq(RedshiftEventCatalog.CLUSTER_SECURITY_GROUPS_UPDATED), eq("event-cluster"), anyString());
        recorded.verify(events).record(eq(RedshiftEventCatalog.CLUSTER_REBOOTED), eq("event-cluster"), anyString());
        recorded.verify(events).record(eq(RedshiftEventCatalog.CLUSTER_DELETED), eq("event-cluster"), anyString());
        recorded.verifyNoMoreInteractions();
    }

    @Test
    void creationEventIsRecordedBeforeAQueuedClusterOperationCanRun() throws Exception {
        when(cm.start(any(), any(), any(), any()))
                .thenReturn(new RedshiftContainerHandle("container", "event-cluster", "localhost", 5432));
        AtomicReference<Cluster> stored = new AtomicReference<>();
        when(clusterBackend.get("event-cluster")).thenAnswer(invocation -> Optional.ofNullable(stored.get()));
        doAnswer(invocation -> {
            stored.set(invocation.getArgument(1));
            return null;
        }).when(clusterBackend).put(eq("event-cluster"), any(Cluster.class));
        AtomicReference<Future<?>> queued = new AtomicReference<>();

        try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
            doAnswer(invocation -> {
                queued.set(executor.submit(() -> service.rebootCluster("event-cluster")));
                assertThrows(TimeoutException.class, () -> queued.get().get(300, TimeUnit.MILLISECONDS),
                        "A queued reboot ran before the creation event was recorded");
                return null;
            }).when(events).record(eq(RedshiftEventCatalog.CLUSTER_CREATED), eq("event-cluster"), anyString());

            service.createCluster("event-cluster", "dc2.large", "admin", "password123");
            queued.get().get(5, TimeUnit.SECONDS);
        }

        InOrder recorded = inOrder(events);
        recorded.verify(events).record(eq(RedshiftEventCatalog.CLUSTER_CREATED), eq("event-cluster"), anyString());
        recorded.verify(events).record(eq(RedshiftEventCatalog.CLUSTER_REBOOTED), eq("event-cluster"), anyString());
    }

    @Test
    void failedClusterOperationsNeverRecordSuccessEvents() {
        when(cm.start(any(), any(), any(), any())).thenThrow(new RuntimeException("startup failed"));
        assertThrows(AwsException.class,
                () -> service.createCluster("event-cluster", "dc2.large", "admin", "password123"));
        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier("event-cluster");
        cluster.setMasterUsername("admin");
        cluster.setMasterPassword("password123");
        cluster.setClusterStatus("available");
        when(clusterBackend.get("event-cluster")).thenReturn(Optional.of(cluster));
        doThrow(new AwsException("InternalFailure", "password change failed", 500))
                .when(cm).alterUserPassword(anyString(), anyString(), anyString(), anyString());
        assertThrows(AwsException.class,
                () -> service.modifyCluster("event-cluster", null, null, "changedPassword123", null, null));
        doThrow(new RuntimeException("dump failed")).when(cm).takeSnapshot(anyString(), anyString(), anyString(), any(Path.class));
        assertThrows(AwsException.class, () -> service.rebootCluster("event-cluster"));
        doThrow(new RuntimeException("proxy stop failed")).when(proxyManager).stopProxy("111111111111:event-cluster");
        assertThrows(AwsException.class, () -> service.deleteCluster("event-cluster"));

        verifyNoInteractions(events);
    }

    @Test
    void managedPasswordClusterRecordsCreationOnlyAfterTheSecretExists() {
        when(cm.start(eq("111111111111"), eq("event-managed"), eq("admin"), anyString()))
                .thenReturn(new RedshiftContainerHandle("container", "event-managed", "localhost", 5432));
        Secret secret = new Secret();
        secret.setArn("arn:aws:secretsmanager:us-east-1:111111111111:secret:event-managed");
        secret.setCurrentVersionId("version-1");
        when(secretsManagerService.createSecret(eq("redshift/event-managed"), anyString(), isNull(),
                anyString(), isNull(), anyList(), eq("redshift"), eq("us-east-1"))).thenReturn(secret);

        service.createClusterWithManagedMasterPassword("event-managed", "dc2.large", "admin", null,
                List.of(), List.of(), null, "us-east-1");

        InOrder recorded = inOrder(secretsManagerService, events);
        recorded.verify(secretsManagerService).createSecret(eq("redshift/event-managed"), anyString(), isNull(),
                anyString(), isNull(), anyList(), eq("redshift"), eq("us-east-1"));
        recorded.verify(events).record(eq(RedshiftEventCatalog.CLUSTER_CREATED), eq("event-managed"), anyString());
        recorded.verifyNoMoreInteractions();
    }

    @Test
    void managedPasswordClusterRolledBackAfterSecretFailureRecordsNoEvents() {
        when(cm.start(eq("111111111111"), eq("event-failed"), eq("admin"), anyString()))
                .thenReturn(new RedshiftContainerHandle("container", "event-failed", "localhost", 5432));
        when(secretsManagerService.createSecret(eq("redshift/event-failed"), anyString(), isNull(),
                anyString(), isNull(), anyList(), eq("redshift"), eq("us-east-1")))
                .thenThrow(new AwsException("InternalFailure", "secret store unavailable", 500));

        assertThrows(AwsException.class, () -> service.createClusterWithManagedMasterPassword(
                "event-failed", "dc2.large", "admin", null, List.of(), List.of(), null, "us-east-1"));

        verify(clusterBackend).delete("event-failed");
        verifyNoInteractions(events);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void snapshotEventsReportStartAndTheActualOutcome(boolean fails) {
        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier("event-cluster");
        cluster.setMasterUsername("admin");
        when(clusterBackend.get("event-cluster")).thenReturn(Optional.of(cluster));
        if (fails) {
            doThrow(new RuntimeException("snapshot failed"))
                    .when(cm).takeSnapshot(anyString(), anyString(), anyString(), any(Path.class));
            assertThrows(AwsException.class, () -> service.createSnapshot("event-snapshot", "event-cluster"));
        } else {
            service.createSnapshot("event-snapshot", "event-cluster");
        }

        InOrder recorded = inOrder(events);
        recorded.verify(events).recordForAccount(eq("111111111111"), eq("us-east-1"),
                eq(RedshiftEventCatalog.SNAPSHOT_STARTED), eq("event-snapshot"), anyString());
        recorded.verify(events).recordForAccount(eq("111111111111"), eq("us-east-1"),
                eq(fails ? RedshiftEventCatalog.SNAPSHOT_FAILED : RedshiftEventCatalog.SNAPSHOT_COMPLETED),
                eq("event-snapshot"), anyString());
        recorded.verifyNoMoreInteractions();
    }

    @Test
    void parameterGroupModifyAndResetRecordUpdatesAfterPersistence() {
        ClusterParameterGroup group = new ClusterParameterGroup("event-pg", "redshift-1.0", "events");
        when(parameterGroupBackend.get(regionalKey("event-pg"))).thenReturn(Optional.of(group));

        service.modifyClusterParameterGroup("event-pg", List.of(new Parameter("max_cursor_result_set_size", "1000")));
        service.resetClusterParameterGroup("event-pg", true, List.of());

        InOrder recorded = inOrder(parameterGroupBackend, events);
        recorded.verify(parameterGroupBackend).flush();
        recorded.verify(events).record(eq(RedshiftEventCatalog.PARAMETER_GROUP_UPDATED), eq("event-pg"), anyString());
        recorded.verify(parameterGroupBackend).flush();
        recorded.verify(events).record(eq(RedshiftEventCatalog.PARAMETER_GROUP_UPDATED), eq("event-pg"), anyString());
        verify(events, times(2)).record(any(), anyString(), anyString());
    }

    @Test
    void invalidParameterGroupResetDoesNotRecordAnUpdate() {
        ClusterParameterGroup group = new ClusterParameterGroup("event-pg", "redshift-1.0", "events");
        when(parameterGroupBackend.get(regionalKey("event-pg"))).thenReturn(Optional.of(group));

        assertThrows(AwsException.class,
                () -> service.resetClusterParameterGroup("event-pg", false, List.of("unknown-parameter")));

        verifyNoInteractions(events);
        verify(parameterGroupBackend, never()).flush();
    }

    @Test
    void createDynamoDbZeroEtlIntegrationRequiresExistingProvisionedResources() {
        String streamArn = "arn:aws:dynamodb:us-east-1:111111111111:table/orders/stream/2026-09-18T00:00:00.000";
        String targetArn = "arn:aws:redshift:us-east-1:111111111111:cluster:warehouse";
        existingStreams.add(streamArn);
        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier("warehouse");
        when(clusterBackend.get("warehouse")).thenReturn(Optional.of(cluster));
        when(integrationBackend.scan(any())).thenReturn(List.of());

        Integration integration = service.createIntegration("orders-to-warehouse", streamArn, targetArn,
                null, null, Map.of(), Map.of(), "us-east-1");

        assertEquals(streamArn, integration.getSourceStreamArn());
        assertEquals("warehouse", integration.getTargetClusterIdentifier());
        assertNotNull(integration.getLandingTableName());
        assertEquals("syncing", integration.getStatus());
        assertFalse(integration.isBackfillCompleted());
    }

    @Test
    void createDynamoDbZeroEtlIntegrationRejectsAMissingStreamWithResourceNotFound() {
        String streamArn = "arn:aws:dynamodb:us-east-1:111111111111:table/orders/stream/2026-09-18T00:00:00.000";

        AwsException error = assertThrows(AwsException.class, () -> service.createIntegration(
                "orders-to-warehouse", streamArn, "arn:aws:redshift:us-east-1:111111111111:cluster:warehouse",
                null, null, Map.of(), Map.of(), "us-east-1"));

        assertEquals("ResourceNotFoundException", error.getErrorCode());
        assertEquals("Stream not found: " + streamArn, error.getMessage());
        assertEquals(400, error.getHttpStatus());
        verify(integrationBackend, never()).put(any(), any());
    }

    @Test
    void updateIntegrationRuntimeStoresACopyOfShardProgressOnlyOnSuccess() {
        String integrationArn = "arn:aws:redshift:us-east-1:111111111111:integration:one";
        Integration integration = new Integration();
        integration.setIntegrationArn(integrationArn);
        when(integrationBackend.keysForAccount("111111111111")).thenReturn(Set.of("one"));
        when(integrationBackend.getForAccount("111111111111", "one")).thenReturn(Optional.of(integration));
        Map<String, String> progress = new HashMap<>(Map.of("shard-1", "s1"));

        service.updateIntegrationRuntime("111111111111", integrationArn, progress, true, null);
        progress.put("shard-1", "s2");

        assertEquals(Map.of("shard-1", "s1"), integration.getShardSequenceNumbers());
        assertEquals("active", integration.getStatus());

        service.updateIntegrationRuntime("111111111111", integrationArn, progress, false, "boom");

        assertEquals(Map.of("shard-1", "s1"), integration.getShardSequenceNumbers());
        assertEquals("failed", integration.getStatus());
        assertEquals("boom", integration.getLastError());
        verify(integrationBackend, times(2)).putForAccount("111111111111", "one", integration);
    }

    @Test
    void updateIntegrationBackfillProgressPersistsCheckpointAndFlipsStatusOnCompletion() {
        String streamArn = "arn:aws:dynamodb:us-east-1:111111111111:table/orders/stream/2026-09-18T00:00:00.000";
        String targetArn = "arn:aws:redshift:us-east-1:111111111111:cluster:warehouse";
        existingStreams.add(streamArn);
        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier("warehouse");
        when(clusterBackend.get("warehouse")).thenReturn(Optional.of(cluster));
        when(integrationBackend.scan(any())).thenReturn(List.of());

        Integration integration = service.createIntegration("orders-to-warehouse", streamArn, targetArn,
                null, null, Map.of(), Map.of(), "us-east-1");

        ArgumentCaptor<String> keyCaptor = ArgumentCaptor.forClass(String.class);
        verify(integrationBackend).put(keyCaptor.capture(), eq(integration));
        String storageKey = keyCaptor.getValue();
        when(integrationBackend.keysForAccount("111111111111")).thenReturn(Set.of(storageKey));
        when(integrationBackend.getForAccount("111111111111", storageKey)).thenReturn(Optional.of(integration));

        service.updateIntegrationBackfillProgress("111111111111", integration.getIntegrationArn(),
                "{\"id\":{\"S\":\"1\"}}", false);
        assertEquals("syncing", integration.getStatus());
        assertEquals("{\"id\":{\"S\":\"1\"}}", integration.getBackfillLastEvaluatedKey());
        assertFalse(integration.isBackfillCompleted());

        service.updateIntegrationBackfillProgress("111111111111", integration.getIntegrationArn(), null, true);
        assertEquals("active", integration.getStatus());
        assertNull(integration.getBackfillLastEvaluatedKey());
        assertTrue(integration.isBackfillCompleted());
    }

    @Test
    void updateIntegrationBackfillProgressOnUnknownIntegrationThrows() {
        when(integrationBackend.keysForAccount("111111111111")).thenReturn(Set.of());

        assertThrows(AwsException.class, () -> service.updateIntegrationBackfillProgress(
                "111111111111", "arn:aws:redshift:us-east-1:111111111111:integration:missing", null, true));
    }

    @Test
    void createDynamoDbZeroEtlIntegrationRejectsServerlessTarget() {
        assertThrows(AwsException.class, () -> service.createIntegration(
                "orders-to-serverless",
                "arn:aws:dynamodb:us-east-1:111111111111:table/orders/stream/2026-09-18T00:00:00.000",
                "arn:aws:redshift-serverless:us-east-1:111111111111:workgroup/analytics",
                null, null, Map.of(), Map.of(), "us-east-1"));
    }

    /** Absolute dump path as {@code createSnapshot} now stores it: under {@code <persistentPath>/redshift-dumps/<accountId>}. */
    private static String dumpPath(String snapshotId) {
        return Paths.get("target/test-data", "redshift-dumps", "111111111111", snapshotId + ".sql")
                .toAbsolutePath().normalize().toString();
    }

    @Test
    void managedMasterPasswordCreatesOwnedSecretAndExposesItsMetadata() {
        when(cm.start(eq("111111111111"), eq("managed-cluster"), eq("admin"), anyString()))
                .thenReturn(new RedshiftContainerHandle("container", "managed-cluster", "localhost", 5432));

        Secret secret = new Secret();
        secret.setArn("arn:aws:secretsmanager:us-east-1:111111111111:secret:redshift-managed");
        secret.setCurrentVersionId("version-1");
        when(secretsManagerService.createSecret(eq("redshift/managed-cluster"), anyString(), isNull(),
                anyString(), eq("arn:aws:kms:us-east-1:111111111111:key/key-1"), anyList(),
                eq("redshift"), eq("us-east-1"))).thenReturn(secret);

        Cluster cluster = service.createClusterWithManagedMasterPassword("managed-cluster", "dc2.large",
                "admin", null, List.of(), List.of(),
                "arn:aws:kms:us-east-1:111111111111:key/key-1", "us-east-1");

        assertEquals(secret.getArn(), cluster.getMasterPasswordSecretArn());
        assertEquals("arn:aws:kms:us-east-1:111111111111:key/key-1", cluster.getMasterPasswordSecretKmsKeyId());
        verify(secretsManagerService).createSecret(eq("redshift/managed-cluster"),
                contains("\"username\":\"admin\""), isNull(), anyString(),
                eq("arn:aws:kms:us-east-1:111111111111:key/key-1"), anyList(), eq("redshift"), eq("us-east-1"));
    }

    @Test
    void managedMasterSecretRotationChangesTheClusterAndProxyPassword() throws Exception {
        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier("managed-cluster");
        cluster.setMasterUsername("admin");
        cluster.setMasterPassword("OldPassword123");
        cluster.setMasterPasswordSecretArn("arn:aws:secretsmanager:us-east-1:111111111111:secret:redshift-managed");
        cluster.setClusterStatus("available");
        when(clusterBackend.scanAllAccountEntries(any())).thenReturn(List.of(
                new AccountAwareStorageBackend.AccountEntry<>("111111111111", "managed-cluster", cluster)));
        when(clusterBackend.getForAccount("111111111111", "managed-cluster")).thenReturn(Optional.of(cluster));

        AtomicReference<String> secretValue = new AtomicReference<>();
        assertTrue(service.supports(cluster.getMasterPasswordSecretArn(), "us-east-1"));
        service.rotate(cluster.getMasterPasswordSecretArn(), "us-east-1", (changeBackend, rollbackBackend) ->
                secretValue.set(changeBackend.get()));

        verify(cm).alterUserPassword(eq("111111111111"), eq("managed-cluster"), eq("admin"),
                argThat(password -> !"OldPassword123".equals(password)));
        verify(proxyManager).updateMasterPassword(eq("111111111111:managed-cluster"),
                argThat(password -> !"OldPassword123".equals(password)));
        assertNotNull(secretValue.get());
        String rotatedPassword = JacksonConfig.jsonMapper().readTree(secretValue.get()).path("password").asString();
        assertEquals(cluster.getMasterPassword(), rotatedPassword);
        assertFalse(rotatedPassword.chars().anyMatch(character -> "'\"/@\\".indexOf(character) >= 0));
    }

    @Test
    void managedRotationReservationBlocksClusterDeletionBeforeMutation() {
        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier("managed-cluster");
        cluster.setMasterPasswordSecretArn("arn:aws:secretsmanager:us-east-1:111111111111:secret:redshift-managed");
        cluster.setClusterStatus("available");
        when(clusterBackend.scanAllAccountEntries(any())).thenReturn(List.of(
                new AccountAwareStorageBackend.AccountEntry<>("111111111111", "managed-cluster", cluster)));
        when(clusterBackend.getForAccount("111111111111", "managed-cluster")).thenReturn(Optional.of(cluster));

        service.reserve(cluster.getMasterPasswordSecretArn(), "us-east-1");

        assertThrows(AwsException.class, () -> service.deleteCluster("managed-cluster"));
        verify(cm, never()).stop("111111111111", "managed-cluster");

        service.release(cluster.getMasterPasswordSecretArn(), "us-east-1");
    }

    @Test
    void managedMasterPasswordRollsBackClusterWhenSecretCreationFails() {
        when(cm.start(eq("111111111111"), eq("failed-managed-cluster"), eq("admin"), anyString()))
                .thenReturn(new RedshiftContainerHandle("container", "failed-managed-cluster", "localhost", 5432));
        when(secretsManagerService.createSecret(eq("redshift/failed-managed-cluster"), anyString(), isNull(),
                anyString(), isNull(), anyList(), eq("redshift"), eq("us-east-1")))
                .thenThrow(new AwsException("InternalFailure", "secret store unavailable", 500));

        assertThrows(AwsException.class, () -> service.createClusterWithManagedMasterPassword(
                "failed-managed-cluster", "dc2.large", "admin", null, List.of(), List.of(), null, "us-east-1"));

        verify(cm).stop("111111111111", "failed-managed-cluster");
        verify(clusterBackend).delete("failed-managed-cluster");
        assertThrows(AwsException.class, () -> service.describeClusters("failed-managed-cluster"));
    }

    @Test
    void onStartRecreatesContainersAcrossAccounts() {
        Cluster clusterA = new Cluster();
        clusterA.setClusterIdentifier("cluster-a");
        clusterA.setMasterUsername("admin");
        clusterA.setMasterPassword("pw-a");
        clusterA.setClusterStatus("available");
        clusterA.setDefaultIamRoleArn("arn:aws:iam::111111111111:role/default-a");
        clusterA.setIamRoleArns(List.of(clusterA.getDefaultIamRoleArn()));

        Cluster clusterB = new Cluster();
        clusterB.setClusterIdentifier("cluster-b");
        clusterB.setMasterUsername("admin");
        clusterB.setMasterPassword("pw-b");
        clusterB.setClusterStatus("available");
        clusterB.setDefaultIamRoleArn("arn:aws:iam::222222222222:role/default-b");
        clusterB.setIamRoleArns(List.of(clusterB.getDefaultIamRoleArn()));

        when(clusterBackend.scanAllAccountEntries(any())).thenReturn(List.of(
                new AccountAwareStorageBackend.AccountEntry<>("111111111111", "cluster-a", clusterA),
                new AccountAwareStorageBackend.AccountEntry<>("222222222222", "cluster-b", clusterB)));
        when(cm.getContainer(anyString(), anyString())).thenReturn(Optional.empty());
        when(cm.adoptOrStart(eq("111111111111"), eq("cluster-a"), eq("admin"), eq("pw-a")))
                .thenReturn(new RedshiftContainerHandle("c-a", "cluster-a", "localhost", 5432));
        when(cm.adoptOrStart(eq("222222222222"), eq("cluster-b"), eq("admin"), eq("pw-b")))
                .thenReturn(new RedshiftContainerHandle("c-b", "cluster-b", "localhost", 5433));

        service.onStart(null);

        // Cluster owned by a second, non-default account must also be recovered
        verify(cm).adoptOrStart("111111111111", "cluster-a", "admin", "pw-a");
        verify(cm).adoptOrStart("222222222222", "cluster-b", "admin", "pw-b");
        verify(proxyManager).startProxy(eq("111111111111:cluster-a"), anyInt(), anyString(), anyInt(), anyString(),
                eq("admin"), eq("pw-a"), eq("dev"), any(), eq(clusterA.getIamRoleArns()), eq(clusterA.getDefaultIamRoleArn()), any());
        verify(proxyManager).startProxy(eq("222222222222:cluster-b"), anyInt(), anyString(), anyInt(), anyString(),
                eq("admin"), eq("pw-b"), eq("dev"), any(), eq(clusterB.getIamRoleArns()), eq(clusterB.getDefaultIamRoleArn()), any());
        verify(clusterBackend).putForAccount(eq("111111111111"), eq("cluster-a"), any(Cluster.class));
        verify(clusterBackend).putForAccount(eq("222222222222"), eq("cluster-b"), any(Cluster.class));
        verify(clusterBackend).flush();
    }

    @Test
    void onStartSkipsClusterWithRunningContainer() {
        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier("cluster-a");
        cluster.setClusterStatus("available");
        when(clusterBackend.scanAllAccountEntries(any())).thenReturn(List.of(
                new AccountAwareStorageBackend.AccountEntry<>("111111111111", "cluster-a", cluster)));
        when(cm.getContainer("111111111111", "cluster-a"))
                .thenReturn(Optional.of(new RedshiftContainerHandle("c-a", "cluster-a", "localhost", 5432)));

        service.onStart(null);

        verify(cm, never()).adoptOrStart(any(), any(), any(), any());
        verify(clusterBackend, never()).putForAccount(any(), any(), any());
    }

    @Test
    void onStartMarksClusterUnavailableOnStartFailure() {
        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier("cluster-a");
        cluster.setMasterUsername("admin");
        cluster.setMasterPassword("pw-a");
        cluster.setClusterStatus("available");
        when(clusterBackend.scanAllAccountEntries(any())).thenReturn(List.of(
                new AccountAwareStorageBackend.AccountEntry<>("111111111111", "cluster-a", cluster)));
        when(cm.getContainer("111111111111", "cluster-a")).thenReturn(Optional.empty());
        when(cm.adoptOrStart(eq("111111111111"), eq("cluster-a"), eq("admin"), eq("pw-a"))).thenThrow(new RuntimeException("docker down"));

        service.onStart(null);

        ArgumentCaptor<Cluster> captor = ArgumentCaptor.forClass(Cluster.class);
        verify(clusterBackend).putForAccount(eq("111111111111"), eq("cluster-a"), captor.capture());
        assertEquals("unavailable", captor.getValue().getClusterStatus());
    }

    @Test
    @SuppressWarnings("unchecked")
    void onStartRestartsTheProxyForAnAdoptedCluster() {
        Cluster persisted = new Cluster();
        persisted.setClusterIdentifier("c1");
        persisted.setMasterUsername("admin");
        persisted.setMasterPassword("Secret123");
        persisted.setClusterStatus("available");
        persisted.setProxyPort(7108);

        AccountAwareStorageBackend.AccountEntry<Cluster> entry = inlineMock(AccountAwareStorageBackend.AccountEntry.class);
        when(entry.value()).thenReturn(persisted);
        when(entry.accountId()).thenReturn("111111111111");
        when(entry.key()).thenReturn("c1");
        when(clusterBackend.scanAllAccountEntries(any())).thenReturn(List.of(entry));
        when(cm.getContainer("111111111111", "c1")).thenReturn(Optional.empty());
        RedshiftContainerHandle handle = mock(RedshiftContainerHandle.class);
        when(handle.getHost()).thenReturn("172.17.0.12");
        when(handle.getPort()).thenReturn(32830);
        when(cm.adoptOrStart("111111111111", "c1", "admin", "Secret123")).thenReturn(handle);

        service.onStart(null);

        verify(proxyManager).startProxy(eq("111111111111:c1"), eq(7108),
                eq("172.17.0.12"), eq(32830), eq("localhost"),
                eq("admin"), eq("Secret123"), eq("dev"), any(), any(), isNull(), any());
    }

    @Test
    void createCluster() {
        when(clusterBackend.get(anyString())).thenReturn(Optional.empty());
        when(cm.start(any(), any(), any(), any())).thenReturn(new RedshiftContainerHandle("c1", "my-cluster", "localhost", 5432));

        Cluster cluster = service.createCluster("my-cluster", "dc2.large", "admin", "password123");
        assertNotNull(cluster);
        assertEquals("my-cluster", cluster.getClusterIdentifier());
        assertEquals("available", cluster.getClusterStatus());
        assertEquals("localhost", cluster.getEndpoint().getAddress());
        verify(clusterBackend, times(2)).put(eq("my-cluster"), any(Cluster.class));
    }

    @Test
    void createClusterWithVpcMetadata() {
        when(clusterBackend.get(anyString())).thenReturn(Optional.empty());
        when(cm.start(any(), any(), any(), any())).thenReturn(new RedshiftContainerHandle("c1", "my-cluster", "localhost", 5432));

        Cluster cluster = service.createCluster("my-cluster", "dc2.large", "admin", "password123",
                "my-subnet-group", List.of("sg-1", "sg-2"));

        assertEquals("my-subnet-group", cluster.getClusterSubnetGroupName());
        assertEquals(List.of("sg-1", "sg-2"), cluster.getVpcSecurityGroupIds());
    }

    @Test
    void createClusterStartsAProxyAndAdvertisesTheProxyEndpoint() {
        when(clusterBackend.get("c1")).thenReturn(Optional.empty());
        when(clusterBackend.accountId()).thenReturn("111111111111");
        RedshiftContainerHandle handle = mock(RedshiftContainerHandle.class);
        when(handle.getHost()).thenReturn("172.17.0.9");
        when(handle.getPort()).thenReturn(32800);
        when(cm.start(eq("111111111111"), eq("c1"), eq("admin"), eq("Secret123"))).thenReturn(handle);

        Cluster cluster = service.createCluster("c1", "dc2.large", "admin", "Secret123");

        // Endpoint is the proxy, not the container.
        assertEquals("localhost", cluster.getEndpoint().getAddress());
        assertTrue(cluster.getEndpoint().getPort() >= 7100 && cluster.getEndpoint().getPort() <= 7199);
        assertEquals("172.17.0.9", cluster.getContainerHost());
        assertEquals(32800, cluster.getContainerPort());
        assertEquals(cluster.getEndpoint().getPort(), cluster.getProxyPort());

        verify(proxyManager).startProxy(eq("111111111111:c1"), eq(cluster.getProxyPort()),
                eq("172.17.0.9"), eq(32800), eq("localhost"),
                eq("admin"), eq("Secret123"), eq("dev"), any(), any(), isNull(), any());
    }

    @Test
    void createClusterAlreadyExists() {
        when(clusterBackend.get("existing-cluster")).thenReturn(Optional.of(new Cluster()));

        assertThrows(AwsException.class, () ->
                service.createCluster("existing-cluster", "dc2.large", "admin", "password123"));
    }

    @Test
    void createClusterRemovesMetadataOnFailure() {
        when(clusterBackend.accountId()).thenReturn("111111111111");
        when(clusterBackend.get("c1")).thenReturn(Optional.empty());
        // Simulate a concurrent GetClusterCredentials landing while the row exists, then fail
        // container startup so the rollback path runs.
        when(cm.start(eq("111111111111"), eq("c1"), eq("admin"), eq("password123")))
                .thenAnswer(inv -> {
                    credentialBroker.issue("111111111111", "c1", "analyst", List.of(), 900);
                    throw new RuntimeException("startup failed");
                });

        assertThrows(AwsException.class, () ->
                service.createCluster("c1", "dc2.large", "admin", "password123"));

        verify(clusterBackend).delete("c1");
        verify(clusterBackend, atLeastOnce()).flush();
        // The rollback that removes the cluster row must also drop that credential.
        assertTrue(credentialBroker.resolve("111111111111", "c1", "analyst").isEmpty());
    }

    @Test
    void createClusterKeepsMetadataWhenProxyStopFails() {
        when(clusterBackend.accountId()).thenReturn("111111111111");
        when(clusterBackend.get("c1")).thenReturn(Optional.empty());
        when(cm.start(eq("111111111111"), eq("c1"), eq("admin"), eq("password123")))
                .thenThrow(new RuntimeException("startup failed"));
        doThrow(new RuntimeException("proxy stop failed"))
                .when(proxyManager).stopProxy("111111111111:c1");

        assertThrows(AwsException.class, () ->
                service.createCluster("c1", "dc2.large", "admin", "password123"));

        verify(clusterBackend, never()).delete("c1");
        verify(clusterBackend, atLeast(1)).put(eq("c1"), argThat(c -> "failed".equals(c.getClusterStatus())));
        verify(clusterBackend, atLeastOnce()).flush();
    }

    @Test
    void restoreFromClusterSnapshotRemovesMetadataOnFailure() {
        when(clusterBackend.accountId()).thenReturn("111111111111");
        Snapshot snapshot = new Snapshot();
        snapshot.setSnapshotIdentifier("snap-1");
        snapshot.setClusterIdentifier("source-c1");
        snapshot.setMasterUsername("admin");
        snapshot.setMasterPassword("password123");
        snapshot.setSqlDump(null);

        when(clusterBackend.get("c1")).thenReturn(Optional.empty());
        when(snapshotBackend.get("snap-1")).thenReturn(Optional.of(snapshot));
        when(cm.start(eq("111111111111"), eq("c1"), eq("admin"), eq("password123")))
                .thenThrow(new RuntimeException("startup failed"));

        assertThrows(AwsException.class, () ->
                service.restoreFromClusterSnapshot("c1", "snap-1"));

        verify(clusterBackend).delete("c1");
        verify(clusterBackend, atLeastOnce()).flush();
    }

    /**
     * A request is authorized on snapshot:<cluster>/<name> for the cluster it names, so a snapshot of the same name
     * taken from another cluster is not found, and nothing is restored, deleted or described.
     */
    @Test
    void restoreFromClusterSnapshotOfAnotherClusterIsNotFound() {
        when(snapshotBackend.get("snap-1")).thenReturn(Optional.of(snapshotOf("snap-1", "protected")));
        when(clusterBackend.get("c1")).thenReturn(Optional.empty());

        AwsException ex = assertThrows(AwsException.class,
                () -> service.restoreFromClusterSnapshot("c1", "snap-1", "allowed", null));
        assertEquals("ClusterSnapshotNotFound", ex.getErrorCode());
        assertEquals(404, ex.getHttpStatus());
        verify(clusterBackend, never()).put(eq("c1"), any());
        verifyNoInteractions(cm);
    }

    @Test
    void tableRestoreSourceRefusesASnapshotOfAnotherRegion() {
        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier("c1");
        cluster.setClusterStatus("available");
        Snapshot snapshot = snapshotOf("snap-1", "c1");
        snapshot.setStatus("available");
        snapshot.setSnapshotArn("arn:aws:redshift:eu-west-1:111111111111:snapshot:c1/snap-1");
        when(clusterBackend.get("c1")).thenReturn(Optional.of(cluster));
        when(snapshotBackend.get("snap-1")).thenReturn(Optional.of(snapshot));

        AwsException ex = assertThrows(AwsException.class, () -> service.tableRestoreSource("c1", "snap-1"));

        assertEquals("ClusterSnapshotNotFound", ex.getErrorCode());
    }

    @Test
    void authorizeSnapshotAccessRecordsTheAccountOnceAndRevokeRemovesIt() {
        Snapshot snapshot = snapshotOf("snap-1", "c1");
        snapshot.setStatus("available");
        snapshot.setSnapshotType("manual");
        when(snapshotBackend.get("snap-1")).thenReturn(Optional.of(snapshot));

        assertTrue(service.authorizeSnapshotAccess("snap-1", null, "222222222222")
                .getAccountsWithRestoreAccess().contains("222222222222"));
        assertEquals("AuthorizationAlreadyExists", assertThrows(AwsException.class,
                () -> service.authorizeSnapshotAccess("snap-1", null, "222222222222")).getErrorCode());
        assertTrue(service.revokeSnapshotAccess("snap-1", null, "222222222222")
                .getAccountsWithRestoreAccess().isEmpty());
        assertEquals("AuthorizationNotFound", assertThrows(AwsException.class,
                () -> service.revokeSnapshotAccess("snap-1", null, "222222222222")).getErrorCode());
    }

    @Test
    void anAutomatedSnapshotCannotBeShared() {
        Snapshot snapshot = snapshotOf("snap-auto", "c1");
        snapshot.setStatus("available");
        snapshot.setSnapshotType("automated");
        when(snapshotBackend.get("snap-auto")).thenReturn(Optional.of(snapshot));

        assertEquals("InvalidClusterSnapshotState", assertThrows(AwsException.class,
                () -> service.authorizeSnapshotAccess("snap-auto", null, "222222222222")).getErrorCode());
    }

    @Test
    void anAccountIdThatIsNotTwelveDigitsIsRefused() {
        assertEquals("InvalidParameterValue", assertThrows(AwsException.class,
                () -> service.authorizeSnapshotAccess("snap-1", null, "not-an-account")).getErrorCode());
    }

    @Test
    void describeSharedSnapshotsListsOnlyWhatTheOwnerAuthorizedTheCallerToRestore() {
        Snapshot shared = snapshotOf("shared", "c1");
        shared.getAccountsWithRestoreAccess().add("111111111111");
        Snapshot hidden = snapshotOf("hidden", "c1");
        when(snapshotBackend.scanForAccount(eq("999999999999"), any())).thenReturn(List.of(shared, hidden));

        assertEquals(List.of(shared), service.describeSharedSnapshots("999999999999", null, null));
        assertEquals(List.of(shared), service.describeSharedSnapshots("999999999999", "shared", "c1"));
        assertEquals("ClusterSnapshotNotFound", assertThrows(AwsException.class,
                () -> service.describeSharedSnapshots("999999999999", "hidden", null)).getErrorCode());
    }

    @Test
    void restoreOfASnapshotTheOwnerHasNotSharedIsDenied() {
        when(snapshotBackend.getForAccount("999999999999", "snap-1")).thenReturn(Optional.of(snapshotOf("snap-1", "c1")));
        when(clusterBackend.get("c1")).thenReturn(Optional.empty());

        AwsException ex = assertThrows(AwsException.class,
                () -> service.restoreFromClusterSnapshot("c1", "snap-1", null, null, "999999999999"));
        assertEquals("AccessToSnapshotDenied", ex.getErrorCode());
        verifyNoInteractions(cm);
    }

    @Test
    void describeSharedSnapshotsAndRestoreDenyCrossRegionSnapshotByName() {
        Snapshot foreignRegionSnap = snapshotOf("shared-foreign", "c1");
        foreignRegionSnap.setSnapshotArn("arn:aws:redshift:eu-west-1:999999999999:snapshot:c1/shared-foreign");
        foreignRegionSnap.getAccountsWithRestoreAccess().add("111111111111");

        when(snapshotBackend.scanForAccount(eq("999999999999"), any())).thenReturn(List.of(foreignRegionSnap));
        assertTrue(service.describeSharedSnapshots("999999999999", null, null).isEmpty());
        assertEquals("ClusterSnapshotNotFound", assertThrows(AwsException.class,
                () -> service.describeSharedSnapshots("999999999999", "shared-foreign", null)).getErrorCode());

        when(snapshotBackend.getForAccount("999999999999", "shared-foreign")).thenReturn(Optional.of(foreignRegionSnap));
        when(clusterBackend.get("c1")).thenReturn(Optional.empty());
        assertEquals("ClusterSnapshotNotFound", assertThrows(AwsException.class,
                () -> service.restoreFromClusterSnapshot("c1", "shared-foreign", null, null, "999999999999")).getErrorCode());
    }

    @Test
    void restoreFromClusterSnapshotWithInvalidOwnerAccountThrowsInvalidParameterValue() {
        assertEquals("InvalidParameterValue", assertThrows(AwsException.class,
                () -> service.restoreFromClusterSnapshot("c1", "snap-1", null, null, "not-an-account")).getErrorCode());
        assertEquals("InvalidParameterValue", assertThrows(AwsException.class,
                () -> service.restoreFromClusterSnapshot("c1", "snap-1", null, null, "12345")).getErrorCode());
    }

    @Test
    void deleteSnapshotOfAnotherClusterIsNotFoundAndKept() {
        when(snapshotBackend.get("snap-1")).thenReturn(Optional.of(snapshotOf("snap-1", "protected")));

        AwsException ex = assertThrows(AwsException.class, () -> service.deleteSnapshot("snap-1", "allowed"));
        assertEquals("ClusterSnapshotNotFound", ex.getErrorCode());
        verify(snapshotBackend, never()).delete("snap-1");

        service.deleteSnapshot("snap-1", "protected");
        verify(snapshotBackend).delete("snap-1");
    }

    @Test
    void describeSnapshotsByIdentifierOfAnotherClusterIsNotFound() {
        when(snapshotBackend.get("snap-1")).thenReturn(Optional.of(snapshotOf("snap-1", "protected")));

        AwsException ex = assertThrows(AwsException.class, () -> service.describeSnapshots("snap-1", "allowed"));
        assertEquals("ClusterSnapshotNotFound", ex.getErrorCode());
        assertEquals(1, service.describeSnapshots("snap-1", "protected").size());
    }

    private static Snapshot snapshotOf(String snapshotIdentifier, String clusterIdentifier) {
        Snapshot snapshot = new Snapshot();
        snapshot.setSnapshotIdentifier(snapshotIdentifier);
        snapshot.setClusterIdentifier(clusterIdentifier);
        snapshot.setSnapshotType("manual");
        return snapshot;
    }

    @Test
    void restoreFromClusterSnapshotKeepsMetadataWhenProxyStopFails() {
        when(clusterBackend.accountId()).thenReturn("111111111111");
        Snapshot snapshot = new Snapshot();
        snapshot.setSnapshotIdentifier("snap-1");
        snapshot.setClusterIdentifier("source-c1");
        snapshot.setMasterUsername("admin");
        snapshot.setMasterPassword("password123");
        snapshot.setSqlDump(null);

        when(clusterBackend.get("c1")).thenReturn(Optional.empty());
        when(snapshotBackend.get("snap-1")).thenReturn(Optional.of(snapshot));
        when(cm.start(eq("111111111111"), eq("c1"), eq("admin"), eq("password123")))
                .thenThrow(new RuntimeException("startup failed"));
        doThrow(new RuntimeException("proxy stop failed"))
                .when(proxyManager).stopProxy("111111111111:c1");

        assertThrows(AwsException.class, () ->
                service.restoreFromClusterSnapshot("c1", "snap-1"));

        verify(clusterBackend, never()).delete("c1");
        verify(clusterBackend, atLeast(1)).put(eq("c1"), argThat(c -> "failed".equals(c.getClusterStatus())));
        verify(clusterBackend, atLeastOnce()).flush();
        InOrder recorded = inOrder(events);
        recorded.verify(events).record(eq(RedshiftEventCatalog.CLUSTER_RESTORE_STARTED), eq("c1"), anyString());
        recorded.verify(events).record(eq(RedshiftEventCatalog.CLUSTER_RESTORE_FAILED), eq("c1"), anyString());
        recorded.verifyNoMoreInteractions();
    }

    @Test
    void describeClusters() {
        Cluster c = new Cluster();
        c.setClusterIdentifier("test-c");
        when(clusterBackend.get("test-c")).thenReturn(Optional.of(c));

        List<Cluster> list = service.describeClusters("test-c");
        assertEquals(1, list.size());
        assertEquals("test-c", list.get(0).getClusterIdentifier());
    }

    @Test
    void describeClustersPagesInIdentifierOrder() {
        List<Cluster> stored = storedClusters(25);
        Collections.reverse(stored);
        when(clusterBackend.scan(any())).thenReturn(stored);

        PaginatedResult<Cluster> first = service.describeClusters(null, 20, null);
        PaginatedResult<Cluster> second = service.describeClusters(null, 20, first.nextToken());

        assertEquals(20, first.items().size());
        assertEquals("cluster-001", first.items().getFirst().getClusterIdentifier());
        assertEquals("cluster-020", first.items().getLast().getClusterIdentifier());
        assertEquals(5, second.items().size());
        assertEquals("cluster-021", second.items().getFirst().getClusterIdentifier());
        assertNull(second.nextToken());
    }

    @Test
    void describeClustersReturnsAtMost100ClustersWithoutMaxRecords() {
        List<Cluster> stored = storedClusters(101);
        when(clusterBackend.scan(any())).thenReturn(stored);

        PaginatedResult<Cluster> page = service.describeClusters(null, null, null);

        assertEquals(100, page.items().size());
        assertNotNull(page.nextToken());
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 19, 101})
    void describeClustersRejectsMaxRecordsOutsideTheRange(int maxRecords) {
        AwsException refused = assertThrows(AwsException.class,
                () -> service.describeClusters(null, maxRecords, null));

        assertEquals("InvalidParameterValue", refused.getErrorCode());
    }

    @Test
    void describeClustersRejectsMalformedMarker() {
        AwsException refused = assertThrows(AwsException.class,
                () -> service.describeClusters(null, null, "!!!"));

        assertEquals("InvalidParameterValue", refused.getErrorCode());
        assertEquals("Invalid Marker.", refused.getMessage());
    }

    @Test
    void describeClustersByIdentifierReturnsThatClusterWithoutAMarker() {
        Cluster cluster = storedCluster("analytics", "us-east-1");

        PaginatedResult<Cluster> page = service.describeClusters("analytics", 20, null);

        assertEquals(List.of(cluster), page.items());
        assertNull(page.nextToken());
        assertEquals("ClusterNotFound", assertThrows(AwsException.class,
                () -> service.describeClusters("missing", 20, null)).getErrorCode());
    }

    @Test
    void describeClustersRejectsAnIdentifierTogetherWithAMarker() {
        List<Cluster> stored = storedClusters(21);
        when(clusterBackend.scan(any())).thenReturn(stored);
        String marker = service.describeClusters(null, 20, null).nextToken();

        AwsException refused = assertThrows(AwsException.class,
                () -> service.describeClusters("cluster-001", null, marker));

        assertEquals("InvalidParameterCombination", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
    }

    private List<Cluster> storedClusters(int count) {
        List<Cluster> stored = new ArrayList<>();
        for (int i = 1; i <= count; i++) {
            stored.add(storedCluster(String.format("cluster-%03d", i), "us-east-1"));
        }
        return stored;
    }

    @Test
    void describeClustersForAccountUsesTheRequestedAccount() {
        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier("test-c");
        when(clusterBackend.getForAccount("222222222222", "test-c")).thenReturn(Optional.of(cluster));

        List<Cluster> list = service.describeClustersForAccount("222222222222", "test-c");

        assertEquals(List.of(cluster), list);
        verify(clusterBackend).getForAccount("222222222222", "test-c");
        verify(clusterBackend, never()).get("test-c");
    }

    @Test
    void deleteCluster() {
        Cluster c = new Cluster();
        c.setClusterIdentifier("test-c");
        when(clusterBackend.get("test-c")).thenReturn(Optional.of(c));

        Cluster deleted = service.deleteCluster("test-c");
        assertEquals("deleting", deleted.getClusterStatus());
        verify(cm).stop("111111111111", "test-c");
        verify(clusterBackend).delete("test-c");
    }

    @Test
    void deleteClusterRevokesItsGetClusterCredentialsCredentials() {
        Cluster c = new Cluster();
        c.setClusterIdentifier("test-c");
        when(clusterBackend.get("test-c")).thenReturn(Optional.of(c));
        credentialBroker.issue("111111111111", "test-c", "analyst", List.of(), 900);

        service.deleteCluster("test-c");

        assertTrue(credentialBroker.resolve("111111111111", "test-c", "analyst").isEmpty());
    }

    @Test
    void deleteClusterAbortsAndKeepsMetadataWhenTheProxyWontStop() {
        Cluster c = new Cluster();
        c.setClusterIdentifier("test-c");
        c.setProxyPort(7107);
        when(clusterBackend.get("test-c")).thenReturn(Optional.of(c));
        doThrow(new RuntimeException("listener close failed"))
                .when(proxyManager).stopProxy("111111111111:test-c");

        AwsException ex = assertThrows(AwsException.class, () -> service.deleteCluster("test-c"));
        assertEquals("InternalFailure", ex.getErrorCode());

        // Container and metadata are left intact so the deletion can be retried.
        verify(cm, never()).stop(anyString(), anyString());
        verify(clusterBackend, never()).delete(anyString());
    }

    @Test
    void deleteClusterRetrySucceedsOnceTheProxyStops() {
        Cluster c = new Cluster();
        c.setClusterIdentifier("test-c");
        c.setProxyPort(7107);
        when(clusterBackend.get("test-c")).thenReturn(Optional.of(c));
        doThrow(new RuntimeException("listener close failed"))
                .doNothing()
                .when(proxyManager).stopProxy("111111111111:test-c");

        assertThrows(AwsException.class, () -> service.deleteCluster("test-c"));
        Cluster deleted = service.deleteCluster("test-c");

        assertEquals("deleting", deleted.getClusterStatus());
        verify(cm).stop("111111111111", "test-c");
        verify(clusterBackend).delete("test-c");
    }

    @Test
    void rebootClusterDumpsAndRestoresData() throws Exception {
        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier("my-cluster");
        cluster.setMasterUsername("admin");
        cluster.setMasterPassword("pw");
        cluster.setClusterStatus("available");
        when(clusterBackend.get("my-cluster")).thenReturn(Optional.of(cluster));
        when(cm.start(eq("111111111111"), eq("my-cluster"), eq("admin"), eq("pw")))
                .thenReturn(new RedshiftContainerHandle("c-rebooted", "my-cluster", "localhost", 5555));
        doAnswer(invocation -> {
            Path dumpFile = invocation.getArgument(3);
            Files.writeString(dumpFile, "-- dump");
            return null;
        }).when(cm).takeSnapshot(eq("111111111111"), eq("my-cluster"), eq("admin"), any(Path.class));

        Cluster rebooted = service.rebootCluster("my-cluster");

        assertEquals("available", rebooted.getClusterStatus());
        // Endpoint now advertises the auth proxy; the restarted container is tracked separately.
        assertEquals(5555, rebooted.getContainerPort());
        assertTrue(rebooted.getEndpoint().getPort() >= 7100 && rebooted.getEndpoint().getPort() <= 7199);
        verify(cm).stop("111111111111", "my-cluster");
        verify(cm).start("111111111111", "my-cluster", "admin", "pw");
        verify(cm).restoreSnapshot(eq("111111111111"), eq("my-cluster"), eq("admin"), any(Path.class));
    }

    @Test
    void rebootClusterRestartsTheProxyOnTheSamePort() {
        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier("c1");
        cluster.setDefaultIamRoleArn("arn:aws:iam::111111111111:role/default");
        cluster.setIamRoleArns(List.of(cluster.getDefaultIamRoleArn()));
        cluster.setMasterUsername("admin");
        cluster.setMasterPassword("Secret123");
        cluster.setProxyPort(7107);
        cluster.setEndpoint(new Endpoint("localhost", 7107));
        when(clusterBackend.get("c1")).thenReturn(Optional.of(cluster));
        when(clusterBackend.accountId()).thenReturn("111111111111");
        RedshiftContainerHandle handle = mock(RedshiftContainerHandle.class);
        when(handle.getHost()).thenReturn("172.17.0.11");
        when(handle.getPort()).thenReturn(32820);
        when(cm.start(eq("111111111111"), eq("c1"), eq("admin"), eq("Secret123"))).thenReturn(handle);

        Cluster rebooted = service.rebootCluster("c1");

        assertEquals(7107, rebooted.getEndpoint().getPort());
        assertEquals("localhost", rebooted.getEndpoint().getAddress());
        assertEquals("172.17.0.11", rebooted.getContainerHost());
        verify(proxyManager).stopProxy("111111111111:c1");
        verify(proxyManager).startProxy(eq("111111111111:c1"), eq(7107),
                eq("172.17.0.11"), eq(32820), eq("localhost"),
                eq("admin"), eq("Secret123"), eq("dev"), any(), eq(cluster.getIamRoleArns()), eq(cluster.getDefaultIamRoleArn()), any());
    }

    @Test
    void rebootClusterNotFound() {
        when(clusterBackend.get("missing")).thenReturn(Optional.empty());

        assertThrows(AwsException.class, () -> service.rebootCluster("missing"));
    }

    @Test
    void rebootClusterTearsDownTheProxyWhenRestoreFails() {
        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier("c1");
        cluster.setMasterUsername("admin");
        cluster.setMasterPassword("Secret123");
        cluster.setProxyPort(7107);
        when(clusterBackend.get("c1")).thenReturn(Optional.of(cluster));
        RedshiftContainerHandle handle = mock(RedshiftContainerHandle.class);
        when(handle.getHost()).thenReturn("172.17.0.11");
        when(handle.getPort()).thenReturn(32820);
        when(cm.start(eq("111111111111"), eq("c1"), eq("admin"), eq("Secret123"))).thenReturn(handle);
        doThrow(new RuntimeException("restore boom"))
                .when(cm).restoreSnapshot(eq("111111111111"), eq("c1"), eq("admin"), any(Path.class));

        assertThrows(AwsException.class, () -> service.rebootCluster("c1"));

        // The proxy started during the reboot must be stopped again on failure, and the
        // replacement container must be stopped too, once before the restart, once in
        // rollback, so it is not left running behind a "failed" cluster.
        verify(proxyManager).startProxy(eq("111111111111:c1"), eq(7107), any(), anyInt(),
                any(), any(), any(), any(), any(), any(), isNull(), any());
        verify(proxyManager, times(2)).stopProxy("111111111111:c1");
        verify(cm, times(2)).stop("111111111111", "c1");
    }

    @Test
    void rebootClusterLeavesTheOriginalContainerAloneWhenTheDumpFails() {
        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier("c1");
        cluster.setMasterUsername("admin");
        cluster.setMasterPassword("Secret123");
        cluster.setProxyPort(7107);
        when(clusterBackend.get("c1")).thenReturn(Optional.of(cluster));
        doThrow(new RuntimeException("dump boom"))
                .when(cm).takeSnapshot(eq("111111111111"), eq("c1"), eq("admin"), any(Path.class));

        assertThrows(AwsException.class, () -> service.rebootCluster("c1"));

        // The dump failed before the original was torn down: rollback must not stop the
        // still-running original container or touch its proxy.
        verify(cm, never()).stop(anyString(), anyString());
        verify(proxyManager, never()).stopProxy(anyString());
    }

    @Test
    void rebootClusterRemovesTheReplacementWhenItsStartupThrows() {
        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier("c1");
        cluster.setMasterUsername("admin");
        cluster.setMasterPassword("Secret123");
        cluster.setProxyPort(7107);
        when(clusterBackend.get("c1")).thenReturn(Optional.of(cluster));
        when(cm.start(eq("111111111111"), eq("c1"), eq("admin"), eq("Secret123")))
                .thenThrow(new RuntimeException("readiness timed out"));

        assertThrows(AwsException.class, () -> service.rebootCluster("c1"));

        // start() can create the container before throwing (readiness check); the
        // original is already gone, so rollback removes anything under the name:
        // once for the original teardown, once for the possible orphan.
        verify(cm, times(2)).stop("111111111111", "c1");

        // The reserved port belongs to the cluster and is not released by reboot rollback;
        // it is released only when the cluster is successfully deleted.
        assertEquals(7107, cluster.getProxyPort());
    }

    @Test
    void rebootClusterKeepsProxyPortWhenRollbackStopFails() {
        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier("c1");
        cluster.setMasterUsername("admin");
        cluster.setMasterPassword("Secret123");
        cluster.setProxyPort(7107);
        when(clusterBackend.accountId()).thenReturn("111111111111");
        when(clusterBackend.get("c1")).thenReturn(Optional.of(cluster));
        when(cm.start(eq("111111111111"), eq("c1"), eq("admin"), eq("Secret123")))
                .thenThrow(new RuntimeException("readiness timed out"));
        
        // The first call stops the proxy during takeSnapshot; the second call happens in rollback.
        doNothing().doThrow(new RuntimeException("stop failed")).when(proxyManager).stopProxy(anyString());

        assertThrows(AwsException.class, () -> service.rebootCluster("c1"));

        assertEquals(7107, cluster.getProxyPort());
    }

    @Test
    void createSnapshot() {
        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier("my-cluster");
        cluster.setMasterUsername("admin");
        cluster.setMasterPassword("secret-pw");
        cluster.setEndpoint(new Endpoint("localhost", 5439));

        when(clusterBackend.get("my-cluster")).thenReturn(Optional.of(cluster));
        when(snapshotBackend.get("my-snapshot")).thenReturn(Optional.empty());
        doNothing().when(cm).takeSnapshot(eq("111111111111"), eq("my-cluster"), eq("admin"), any(Path.class));

        Snapshot snapshot = service.createSnapshot("my-snapshot", "my-cluster");
        assertNotNull(snapshot);
        assertEquals("my-snapshot", snapshot.getSnapshotIdentifier());
        assertEquals("my-cluster", snapshot.getClusterIdentifier());
        assertEquals("available", snapshot.getStatus());
        assertEquals("admin", snapshot.getMasterUsername());
        // Password captured at snapshot time so restore can recover it after the source cluster is gone
        assertEquals("secret-pw", snapshot.getMasterPassword());
        assertEquals(5439, snapshot.getPort());
        assertEquals("arn:aws:redshift:us-east-1:111111111111:snapshot:my-cluster/my-snapshot",
                snapshot.getSnapshotArn());
        assertNotNull(snapshot.getSnapshotCreateTime());
        // sqlDump is now an absolute path scoped by account to avoid collisions across accounts
        assertTrue(snapshot.getSqlDump().contains("111111111111"));
        assertTrue(snapshot.getSqlDump().endsWith("my-snapshot.sql"));
        verify(snapshotBackend).putAllAtomically(Map.of("my-snapshot", snapshot));
        verify(snapshotBackend).flush();
        verify(cm).takeSnapshot(eq("111111111111"), eq("my-cluster"), eq("admin"), any(Path.class));
    }

    @Test
    void createSnapshotClusterNotFound() {
        when(clusterBackend.get("missing-cluster")).thenReturn(Optional.empty());

        assertThrows(AwsException.class, () ->
                service.createSnapshot("snap-1", "missing-cluster"));
    }

    @Test
    void createSnapshotAlreadyExists() {
        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier("my-cluster");
        when(clusterBackend.get("my-cluster")).thenReturn(Optional.of(cluster));
        when(snapshotBackend.get("snap-1")).thenReturn(Optional.of(new Snapshot()));

        assertThrows(AwsException.class, () ->
                service.createSnapshot("snap-1", "my-cluster"));
    }

    @Test
    void createSnapshotRejectsTraversalOrMalformedIdentifier() {
        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier("my-cluster");
        cluster.setMasterUsername("admin");
        when(clusterBackend.get("my-cluster")).thenReturn(Optional.of(cluster));
        when(snapshotBackend.get(anyString())).thenReturn(Optional.empty());

        String[] bad = {
                "../evil", "../../etc/cron.d/x", "/etc/passwd", "a/b", "a\\b",
                "foo/../bar", "-leading", "trailing-", "double--hyphen", "1startsdigit", "", "has space",
        };
        for (String id : bad) {
            AwsException ex = assertThrows(AwsException.class,
                    () -> service.createSnapshot(id, "my-cluster"), "expected rejection for: " + id);
            assertEquals("InvalidParameterValue", ex.getErrorCode(), id);
            assertEquals(400, ex.getHttpStatus(), id);
        }
        verify(cm, never()).takeSnapshot(any(), any(), any(), any(Path.class));
        verify(snapshotBackend, never()).put(anyString(), any(Snapshot.class));
    }

    private Snapshot automatedSnapshot(String identifier) {
        Snapshot snapshot = new Snapshot();
        snapshot.setSnapshotIdentifier(identifier);
        snapshot.setClusterIdentifier("my-cluster");
        snapshot.setSnapshotType("automated");
        snapshot.setStatus("available");
        snapshot.setMasterUsername("admin");
        snapshot.setMasterPassword("secret-pw");
        snapshot.setPort(5439);
        snapshot.setAutomatedSnapshotRetentionPeriod(7);
        when(snapshotBackend.get(identifier)).thenReturn(Optional.of(snapshot));
        return snapshot;
    }

    private void targetSnapshotIsFree(String identifier) {
        when(snapshotBackend.get(identifier)).thenReturn(Optional.empty());
        when(snapshotCopyBackend.get(anyString())).thenReturn(Optional.empty());
    }

    private void assertCopyFails(String errorCode, int status, String source, String target, String cluster,
                                 Integer retention) {
        AwsException ex = assertThrows(AwsException.class, () ->
                service.copyClusterSnapshot(source, target, cluster, retention));
        assertEquals(errorCode, ex.getErrorCode());
        assertEquals(status, ex.getHttpStatus());
    }

    @Test
    void copyClusterSnapshotSuccess() {
        Snapshot source = automatedSnapshot("auto-snap-1");
        source.setKmsKeyId("orig-key");
        source.setTags(Map.of("Env", "Test"));
        source.setCopiedToRegions(new HashSet<>(Set.of("us-west-2")));
        source.getAccountsWithRestoreAccess().add("222222222222");
        targetSnapshotIsFree("manual-copy-1");

        Snapshot copy = service.copyClusterSnapshot("auto-snap-1", "manual-copy-1", null, 30);

        assertEquals("manual-copy-1", copy.getSnapshotIdentifier());
        assertEquals("my-cluster", copy.getClusterIdentifier());
        assertEquals("manual", copy.getSnapshotType());
        assertEquals("available", copy.getStatus());
        assertEquals(30, copy.getManualSnapshotRetentionPeriod());
        assertNull(copy.getAutomatedSnapshotRetentionPeriod());
        assertEquals("orig-key", copy.getKmsKeyId());
        assertEquals(Map.of("Env", "Test"), copy.getTags());
        assertTrue(copy.getCopiedToRegions().isEmpty());
        assertTrue(copy.getAccountsWithRestoreAccess().isEmpty());
        verify(snapshotBackend).putAllAtomically(any());
        verify(snapshotBackend).flush();
    }

    @Test
    void copyClusterSnapshotDefaultsToIndefiniteRetention() {
        automatedSnapshot("auto-snap-1");
        targetSnapshotIsFree("manual-copy-1");

        Snapshot copy = service.copyClusterSnapshot("auto-snap-1", "manual-copy-1", "my-cluster", null);

        assertEquals(-1, copy.getManualSnapshotRetentionPeriod());
    }

    @Test
    void copyClusterSnapshotSourceNotFound() {
        targetSnapshotIsFree("missing-snap");
        targetSnapshotIsFree("manual-copy-1");

        assertCopyFails("ClusterSnapshotNotFound", 404, "missing-snap", "manual-copy-1", null, -1);
    }

    @Test
    void copyClusterSnapshotClusterMismatch() {
        automatedSnapshot("auto-snap-1");
        targetSnapshotIsFree("manual-copy-1");

        assertCopyFails("ClusterSnapshotNotFound", 404, "auto-snap-1", "manual-copy-1", "wrong-cluster", -1);
    }

    @Test
    void copyClusterSnapshotManualSourceRejected() {
        automatedSnapshot("manual-snap-1").setSnapshotType("manual");
        targetSnapshotIsFree("manual-copy-1");

        assertCopyFails("InvalidClusterSnapshotState", 400, "manual-snap-1", "manual-copy-1", null, -1);
    }

    @Test
    void copyClusterSnapshotSourceNotAvailable() {
        automatedSnapshot("auto-snap-1").setStatus("creating");
        targetSnapshotIsFree("manual-copy-1");

        assertCopyFails("InvalidClusterSnapshotState", 400, "auto-snap-1", "manual-copy-1", null, -1);
    }

    @Test
    void copyClusterSnapshotTargetAlreadyExists() {
        when(snapshotBackend.get("manual-copy-1")).thenReturn(Optional.of(new Snapshot()));
        when(snapshotCopyBackend.get(anyString())).thenReturn(Optional.empty());

        assertCopyFails("ClusterSnapshotAlreadyExists", 400, "auto-snap-1", "manual-copy-1", null, -1);
    }

    @Test
    void copyClusterSnapshotInvalidRetentionPeriod() {
        assertCopyFails("InvalidRetentionPeriodFault", 400, "auto-snap-1", "manual-copy-1", null, 0);
    }

    @Test
    void copyClusterSnapshotInvalidTargetIdentifier() {
        assertCopyFails("InvalidParameterValue", 400, "auto-snap-1", "bad--name", null, -1);
    }

    @Test
    void copyClusterSnapshotCopiesDumpAndCleansUpOnPersistenceFailure() throws Exception {
        Path dumpDir = Paths.get("target/test-data").resolve("redshift-dumps").resolve("111111111111")
                .toAbsolutePath().normalize();
        Files.createDirectories(dumpDir);
        Path sourceDump = dumpDir.resolve("auto-snap-src.sql");
        Files.writeString(sourceDump, "SELECT 1;");
        automatedSnapshot("auto-snap-src").setSqlDump(sourceDump.toString());
        targetSnapshotIsFree("manual-copy-dump");
        targetSnapshotIsFree("manual-copy-fail");

        Snapshot copy = service.copyClusterSnapshot("auto-snap-src", "manual-copy-dump", null, -1);
        Path copiedDump = Paths.get(copy.getSqlDump());
        assertNotEquals(sourceDump, copiedDump);
        assertEquals(dumpDir, copiedDump.getParent());
        assertEquals("SELECT 1;", Files.readString(copiedDump));

        try (Stream<Path> before = Files.list(dumpDir)) {
            Set<Path> existing = before.collect(Collectors.toSet());
            doThrow(new RuntimeException("Simulated storage write error"))
                    .when(snapshotBackend).putAllAtomically(any());

            assertThrows(RuntimeException.class, () ->
                    service.copyClusterSnapshot("auto-snap-src", "manual-copy-fail", null, -1));

            try (Stream<Path> after = Files.list(dumpDir)) {
                assertEquals(existing, after.collect(Collectors.toSet()));
            }
        } finally {
            Files.deleteIfExists(sourceDump);
            Files.deleteIfExists(copiedDump);
        }
    }

    @Test
    void modifyClusterSnapshotSuccess() {
        Snapshot manualSnap = snapshotOf("snap-1", "my-cluster");
        manualSnap.setStatus("available");
        manualSnap.setManualSnapshotRetentionPeriod(-1);

        when(snapshotBackend.get("snap-1")).thenReturn(Optional.of(manualSnap));
        when(snapshotCopyBackend.get(anyString())).thenReturn(Optional.empty());

        Snapshot modified = service.modifyClusterSnapshot("snap-1", 45);

        assertNotNull(modified);
        assertEquals(45, modified.getManualSnapshotRetentionPeriod());
        verify(snapshotBackend).putAllAtomically(any());
        verify(snapshotBackend).flush();
    }

    @Test
    void modifyClusterSnapshotNotFound() {
        when(snapshotBackend.get("missing-snap")).thenReturn(Optional.empty());
        when(snapshotCopyBackend.get(anyString())).thenReturn(Optional.empty());

        AwsException ex = assertThrows(AwsException.class, () ->
                service.modifyClusterSnapshot("missing-snap", 30));
        assertEquals("ClusterSnapshotNotFound", ex.getErrorCode());
        assertEquals(404, ex.getHttpStatus());
    }

    @Test
    void modifyClusterSnapshotAutomatedSnapshotRejected() {
        automatedSnapshot("auto-snap-1");
        when(snapshotCopyBackend.get(anyString())).thenReturn(Optional.empty());

        AwsException ex = assertThrows(AwsException.class, () ->
                service.modifyClusterSnapshot("auto-snap-1", 30));
        assertEquals("InvalidClusterSnapshotState", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
    }

    @Test
    void modifyClusterSnapshotNotAvailableRejected() {
        Snapshot manualSnap = snapshotOf("snap-1", "my-cluster");
        manualSnap.setStatus("creating");

        when(snapshotBackend.get("snap-1")).thenReturn(Optional.of(manualSnap));
        when(snapshotCopyBackend.get(anyString())).thenReturn(Optional.empty());

        AwsException ex = assertThrows(AwsException.class, () ->
                service.modifyClusterSnapshot("snap-1", 30));
        assertEquals("InvalidClusterSnapshotState", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
    }

    @Test
    void modifyClusterSnapshotInvalidRetentionPeriod() {
        AwsException ex1 = assertThrows(AwsException.class, () ->
                service.modifyClusterSnapshot("snap-1", 0));
        assertEquals("InvalidRetentionPeriodFault", ex1.getErrorCode());
        assertEquals(400, ex1.getHttpStatus());

        AwsException ex2 = assertThrows(AwsException.class, () ->
                service.modifyClusterSnapshot("snap-1", 3654));
        assertEquals("InvalidRetentionPeriodFault", ex2.getErrorCode());
        assertEquals(400, ex2.getHttpStatus());
    }

    @Test
    void modifyClusterSnapshotWithoutRetentionPreservesExistingSettings() {
        Snapshot snapshot = snapshotOf("snap-1", "my-cluster");
        snapshot.setStatus("available");
        snapshot.setManualSnapshotRetentionPeriod(7);
        when(snapshotBackend.get("snap-1")).thenReturn(Optional.of(snapshot));

        Snapshot modified = service.modifyClusterSnapshot("snap-1", null, true);

        assertSame(snapshot, modified);
        assertEquals(7, modified.getManualSnapshotRetentionPeriod());
        verify(snapshotBackend, never()).putAllAtomically(any());
        verify(snapshotBackend, never()).deleteAllAtomically(any());
    }

    @Test
    void modifyClusterUpdatesMetadataAndPassword() {
        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier("my-cluster");
        cluster.setNodeType("dc2.large");
        cluster.setMasterUsername("admin");
        cluster.setMasterPassword("old-pw");
        when(clusterBackend.get("my-cluster")).thenReturn(Optional.of(cluster));

        Cluster updated = service.modifyCluster("my-cluster", "ra3.xlplus", null, "new-pw", null, null);

        assertEquals("ra3.xlplus", updated.getNodeType());
        assertEquals("new-pw", updated.getMasterPassword());
        verify(cm).alterUserPassword("111111111111", "my-cluster", "admin", "new-pw");
        verify(clusterBackend).put(eq("my-cluster"), any(Cluster.class));
        verify(clusterBackend).flush();
    }

    @Test
    void modifyClusterUpdatesVpcSecurityGroups() {
        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier("my-cluster");
        cluster.setMasterUsername("admin");
        when(clusterBackend.get("my-cluster")).thenReturn(Optional.of(cluster));
        when(parameterGroupBackend.get(regionalKey("custom-pg")))
                .thenReturn(Optional.of(new ClusterParameterGroup("custom-pg", "redshift-1.0", "custom pg")));

        Cluster updated = service.modifyCluster("my-cluster", null, null, null, "custom-pg", List.of("sg-9"));

        assertEquals("custom-pg", updated.getClusterParameterGroupName());
        assertEquals(List.of("sg-9"), updated.getVpcSecurityGroupIds());
        verify(cm, never()).alterUserPassword(any(), any(), any(), any());
    }

    @Test
    void modifyClusterRefusesAParameterGroupThatDoesNotExist() {
        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier("my-cluster");
        cluster.setMasterUsername("admin");
        cluster.setClusterParameterGroupName("default.redshift-1.0");
        when(clusterBackend.get("my-cluster")).thenReturn(Optional.of(cluster));
        when(parameterGroupBackend.get(regionalKey("deleted-pg"))).thenReturn(Optional.empty());

        AwsException refused = assertThrows(AwsException.class,
                () -> service.modifyCluster("my-cluster", null, null, null, "deleted-pg", null));

        assertEquals("ClusterParameterGroupNotFound", refused.getErrorCode());
        assertEquals("Cluster parameter group deleted-pg not found", refused.getMessage());
        assertEquals("default.redshift-1.0", cluster.getClusterParameterGroupName());
        verify(clusterBackend, never()).put(eq("my-cluster"), any(Cluster.class));
    }

    @Test
    void modifyClusterRefusingAParameterGroupLeavesThePasswordAndNodeTypeUntouched() {
        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier("my-cluster");
        cluster.setNodeType("dc2.large");
        cluster.setMasterUsername("admin");
        cluster.setMasterPassword("old-pw");
        cluster.setClusterParameterGroupName("default.redshift-1.0");
        when(clusterBackend.get("my-cluster")).thenReturn(Optional.of(cluster));
        when(parameterGroupBackend.get(regionalKey("deleted-pg"))).thenReturn(Optional.empty());

        AwsException refused = assertThrows(AwsException.class,
                () -> service.modifyCluster("my-cluster", "ra3.xlplus", null, "new-pw", "deleted-pg", null));

        assertEquals("ClusterParameterGroupNotFound", refused.getErrorCode());
        assertEquals("old-pw", cluster.getMasterPassword());
        assertEquals("dc2.large", cluster.getNodeType());
        verify(cm, never()).alterUserPassword(any(), any(), any(), any());
        verify(proxyManager, never()).updateMasterPassword(any(), any());
        verify(clusterBackend, never()).put(eq("my-cluster"), any(Cluster.class));
    }

    @Test
    void modifyClusterTakesTheDefaultParameterGroup() {
        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier("my-cluster");
        cluster.setMasterUsername("admin");
        cluster.setClusterParameterGroupName("custom-pg");
        when(clusterBackend.get("my-cluster")).thenReturn(Optional.of(cluster));

        Cluster updated = service.modifyCluster("my-cluster", null, null, null, "default.redshift-1.0", null);

        assertEquals("default.redshift-1.0", updated.getClusterParameterGroupName());
    }

    @Test
    void modifyClusterNotFound() {
        when(clusterBackend.get("missing")).thenReturn(Optional.empty());

        assertThrows(AwsException.class, () ->
                service.modifyCluster("missing", "ra3.xlplus", null, null, null, null));
    }

    @Test
    void modifyClusterIamRolesAddsAndRemovesRolesAndUpdatesTheProxy() {
        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier("c1");
        cluster.setIamRoleArns(List.of("arn:aws:iam::111111111111:role/old", "arn:aws:iam::111111111111:role/keep"));
        when(clusterBackend.get("c1")).thenReturn(Optional.of(cluster));
        when(clusterBackend.accountId()).thenReturn("111111111111");

        Cluster updated = service.modifyClusterIamRoles("c1",
                List.of("arn:aws:iam::111111111111:role/new", "arn:aws:iam::111111111111:role/keep"),
                List.of("arn:aws:iam::111111111111:role/old"));

        assertEquals(List.of("arn:aws:iam::111111111111:role/keep", "arn:aws:iam::111111111111:role/new"),
                updated.getIamRoleArns());
        verify(proxyManager).updateIamRoles("111111111111:c1", updated.getIamRoleArns(), null);
        verify(clusterBackend).put(eq("c1"), any(Cluster.class));
        verify(clusterBackend).flush();
    }

    @Test
    void describeLoggingStatusDefaultsToDisabled() {
        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier("my-cluster");
        when(clusterBackend.get("my-cluster")).thenReturn(Optional.of(cluster));

        Cluster result = service.describeLoggingStatus("my-cluster");

        assertFalse(result.isLoggingEnabled());
        assertNull(result.getLoggingBucketName());
    }

    @Test
    void describeLoggingStatusNotFound() {
        when(clusterBackend.get("missing")).thenReturn(Optional.empty());

        assertThrows(AwsException.class, () -> service.describeLoggingStatus("missing"));
    }

    @Test
    void enableLogging() {
        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier("my-cluster");
        when(clusterBackend.get("my-cluster")).thenReturn(Optional.of(cluster));

        Cluster result = service.enableLogging("my-cluster", "my-bucket", "logs/", null, null);

        assertTrue(result.isLoggingEnabled());
        assertEquals("my-bucket", result.getLoggingBucketName());
        assertEquals("logs/", result.getLoggingS3KeyPrefix());
        verify(clusterBackend).put(eq("my-cluster"), any(Cluster.class));
        verify(clusterBackend).flush();
    }

    @Test
    void enableLoggingRejectsPrefixStartingWithSlash() {
        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier("my-cluster");
        when(clusterBackend.get("my-cluster")).thenReturn(Optional.of(cluster));

        AwsException ex = assertThrows(AwsException.class, () ->
                service.enableLogging("my-cluster", "my-bucket", "/logs", null, null));
        assertEquals("InvalidS3KeyPrefixFault", ex.getErrorCode());
    }

    @Test
    void enableLoggingRejectsNonexistentS3Bucket() {
        S3Service mockS3 = mock(S3Service.class);
        when(mockS3.bucketExists("missing-bucket")).thenReturn(false);
        RedshiftService s3AwareService = s3Service(mockS3, null);

        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier("my-cluster");
        when(clusterBackend.get("my-cluster")).thenReturn(Optional.of(cluster));

        AwsException ex = assertThrows(AwsException.class, () ->
                s3AwareService.enableLogging("my-cluster", "missing-bucket", "logs", null, null));
        assertEquals("BucketNotFoundFault", ex.getErrorCode());
    }

    @Test
    void enableLoggingRejectsInsufficientS3BucketPolicy() {
        S3Service mockS3 = mock(S3Service.class);
        when(mockS3.bucketExists("audit-bucket")).thenReturn(true);
        when(mockS3.bucketPartition("audit-bucket")).thenReturn("aws"); // partition-literal: mock test partition
        ServiceCallAuthorizer authorizer = mock(ServiceCallAuthorizer.class);
        when(authorizer.authorize(eq("redshift"), eq("s3:GetBucketAcl"), anyString(), anyString(), anyString(), anyMap()))
                .thenReturn(Decision.DENY);

        RedshiftService s3AwareService = s3Service(mockS3, authorizer);

        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier("my-cluster");
        when(clusterBackend.get("my-cluster")).thenReturn(Optional.of(cluster));

        AwsException ex = assertThrows(AwsException.class, () ->
                s3AwareService.enableLogging("my-cluster", "audit-bucket", "logs", null, null));
        assertEquals("InsufficientS3BucketPolicyFault", ex.getErrorCode());
    }

    @Test
    void enableLoggingRejectsUnknownLogDestinationType() {
        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier("my-cluster");
        when(clusterBackend.get("my-cluster")).thenReturn(Optional.of(cluster));

        AwsException ex = assertThrows(AwsException.class, () ->
                service.enableLogging("my-cluster", "my-bucket", "logs", "unsupported-dest", null));
        assertEquals("InvalidParameterValue", ex.getErrorCode());
        assertTrue(ex.getMessage().contains("LogDestinationType must be one of"));
        assertFalse(cluster.isLoggingEnabled());
        verify(clusterBackend, never()).put(anyString(), any());
        verify(clusterBackend, never()).putForAccount(anyString(), anyString(), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void enableLoggingAuthorizesBucketPolicyWithRequestedRegionCondition() {
        S3Service mockS3 = mock(S3Service.class);
        when(mockS3.bucketExists("audit-bucket")).thenReturn(true);
        when(mockS3.bucketPartition("audit-bucket")).thenReturn("aws"); // partition-literal: mock test partition
        ServiceCallAuthorizer authorizer = mock(ServiceCallAuthorizer.class);
        when(authorizer.authorize(eq("redshift"), anyString(), anyString(), anyString(), anyString(), anyMap()))
                .thenAnswer(invocation -> {
                    Map<String, List<String>> keys = invocation.getArgument(5);
                    if (keys != null && List.of("us-east-1").equals(keys.get("aws:RequestedRegion"))) {
                        return Decision.ALLOW;
                    }
                    return Decision.DENY;
                });

        RedshiftService s3AwareService = s3Service(mockS3, authorizer);

        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier("my-cluster");
        when(clusterBackend.get("my-cluster")).thenReturn(Optional.of(cluster));

        Cluster result = s3AwareService.enableLogging("my-cluster", "audit-bucket", "cluster-logs", "s3", null);
        assertTrue(result.isLoggingEnabled());
    }

    @Test
    @SuppressWarnings("unchecked")
    void enableLoggingAuthorizesPutObjectWithRealDeliveryPathAndRequestedRegion() {
        S3Service mockS3 = mock(S3Service.class);
        when(mockS3.bucketExists("audit-bucket")).thenReturn(true);
        when(mockS3.bucketPartition("audit-bucket")).thenReturn("aws"); // partition-literal: mock test partition
        ServiceCallAuthorizer authorizer = mock(ServiceCallAuthorizer.class);
        when(authorizer.authorize(anyString(), anyString(), anyString(), anyString(), anyString(), anyMap()))
                .thenReturn(Decision.ALLOW);

        RedshiftService s3AwareService = s3Service(mockS3, authorizer);

        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier("my-cluster");
        when(clusterBackend.get("my-cluster")).thenReturn(Optional.of(cluster));

        s3AwareService.enableLogging("my-cluster", "audit-bucket", "cluster-logs", "s3", null);

        ArgumentCaptor<String> objectArnCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Map<String, List<String>>> keysCaptor = ArgumentCaptor.forClass(Map.class);
        verify(authorizer).authorize(eq("redshift"), eq("s3:GetBucketAcl"),
                eq("arn:aws:s3:::audit-bucket"), // partition-literal: mock test partition
                anyString(), anyString(), anyMap());
        verify(authorizer).authorize(eq("redshift"), eq("s3:PutObject"), objectArnCaptor.capture(),
                anyString(), anyString(), keysCaptor.capture());

        assertTrue(objectArnCaptor.getValue().contains("audit-bucket/cluster-logs/AWSLogs/111111111111/redshift/"));
        assertEquals(List.of("us-east-1"), keysCaptor.getValue().get("aws:RequestedRegion"));
    }

    private RedshiftService s3Service(S3Service s3, ServiceCallAuthorizer authorizer) {
        return new RedshiftService(sf, cm, config, regionResolver, proxyManager,
                dockerHostResolver, credentialBroker, secretsManagerService, JacksonConfig.jsonMapper(),
                null, null, events, integrationEvents, null, null, s3, authorizer);
    }

    @Test
    void recordAuditDeliveryOutcomeDoesNotUpdateDisabledCluster() {
        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier("my-cluster");
        cluster.setLoggingEnabled(false);
        when(clusterBackend.getForAccount("111111111111", "my-cluster")).thenReturn(Optional.of(cluster));

        Instant ts = Instant.parse("2026-11-06T15:30:00Z");
        service.recordAuditDeliveryOutcome("111111111111", "my-cluster", 1L, ts, true, null);
        assertNull(cluster.getLastSuccessfulDeliveryTime());
        assertNull(cluster.getLastFailureTime());
        verify(clusterBackend, never()).putForAccount(anyString(), anyString(), any());
    }

    @Test
    void recordAuditDeliveryOutcomeUpdatesClusterStatus() {
        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier("my-cluster");
        cluster.setLoggingEnabled(true);
        cluster.setLoggingGeneration(1L);
        when(clusterBackend.getForAccount("111111111111", "my-cluster")).thenReturn(Optional.of(cluster));

        Instant ts = Instant.parse("2026-11-06T15:30:00Z");
        service.recordAuditDeliveryOutcome("111111111111", "my-cluster", 1L, ts, true, null);
        assertEquals(ts, cluster.getLastSuccessfulDeliveryTime());
        assertNull(cluster.getLastFailureTime());
        assertNull(cluster.getLastFailureMessage());

        Instant failTs = Instant.parse("2026-11-06T15:31:00Z");
        service.recordAuditDeliveryOutcome("111111111111", "my-cluster", 1L, failTs, false, "timeout");
        assertEquals(ts, cluster.getLastSuccessfulDeliveryTime());
        assertEquals(failTs, cluster.getLastFailureTime());
        assertEquals("timeout", cluster.getLastFailureMessage());
    }

    @Test
    void recordAuditDeliveryOutcomeIgnoresStaleGenerationOutcome() {
        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier("my-cluster");
        cluster.setLoggingEnabled(true);
        cluster.setLoggingGeneration(2L);
        when(clusterBackend.getForAccount("111111111111", "my-cluster")).thenReturn(Optional.of(cluster));

        Instant ts = Instant.parse("2026-11-06T15:30:00Z");
        service.recordAuditDeliveryOutcome("111111111111", "my-cluster", 1L, ts, true, null);
        assertNull(cluster.getLastSuccessfulDeliveryTime());
        assertNull(cluster.getLastFailureTime());
        verify(clusterBackend, never()).putForAccount(anyString(), anyString(), any());
    }

    @Test
    void recordAuditDeliveryOutcomeSucceedsDuringPasswordRotation() {
        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier("my-cluster");
        cluster.setClusterStatus("available");
        cluster.setLoggingEnabled(true);
        cluster.setLoggingGeneration(1L);
        cluster.setMasterPasswordSecretArn("arn:aws:secretsmanager:us-east-1:111111111111:secret:redshift-pass");
        when(clusterBackend.scanAllAccountEntries(any())).thenReturn(List.of(
                new AccountAwareStorageBackend.AccountEntry<>("111111111111", "my-cluster", cluster)));
        when(clusterBackend.getForAccount("111111111111", "my-cluster")).thenReturn(Optional.of(cluster));

        service.reserve("arn:aws:secretsmanager:us-east-1:111111111111:secret:redshift-pass", "us-east-1");

        Instant ts = Instant.parse("2026-11-06T15:30:00Z");
        service.recordAuditDeliveryOutcome("111111111111", "my-cluster", 1L, ts, true, null);
        assertEquals(ts, cluster.getLastSuccessfulDeliveryTime());

        service.release("arn:aws:secretsmanager:us-east-1:111111111111:secret:redshift-pass", "us-east-1");
    }

    @Test
    void recordAuditDeliveryOutcomeUsesSuppliedAccountIdRegardlessOfRequestContext() {
        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier("my-cluster");
        cluster.setLoggingEnabled(true);
        cluster.setLoggingGeneration(1L);
        when(clusterBackend.getForAccount("999999999999", "my-cluster")).thenReturn(Optional.of(cluster));

        Instant ts = Instant.parse("2026-11-06T15:30:00Z");
        service.recordAuditDeliveryOutcome("999999999999", "my-cluster", 1L, ts, true, null);

        assertEquals(ts, cluster.getLastSuccessfulDeliveryTime());
        verify(clusterBackend).putForAccount("999999999999", "my-cluster", cluster);
        verify(clusterBackend, never()).put(anyString(), any());
    }

    @Test
    void recordAuditDeliveryOutcomeSerializesUnderAccountClusterLockWithoutDerivingAccountFromRequestContext() throws Exception {
        String accountId = "999999999999";
        String clusterId = "locked-cluster";
        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier(clusterId);
        cluster.setLoggingEnabled(true);
        cluster.setLoggingGeneration(1L);

        when(clusterBackend.getForAccount(accountId, clusterId)).thenReturn(Optional.of(cluster));

        CountDownLatch inLock = new CountDownLatch(1);
        CountDownLatch releaseLock = new CountDownLatch(1);
        CountDownLatch outcomeStarted = new CountDownLatch(1);
        AtomicReference<Thread> outcomeThread = new AtomicReference<>();

        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            Future<?> holdingLock = executor.submit(() -> {
                service.withResourceLock(accountId, "cluster", clusterId, () -> {
                    inLock.countDown();
                    try {
                        assertTrue(releaseLock.await(5, TimeUnit.SECONDS));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return null;
                });
            });

            assertTrue(inLock.await(2, TimeUnit.SECONDS));

            Instant ts = Instant.parse("2026-11-06T15:30:00Z");
            Future<?> outcome = executor.submit(() -> {
                outcomeThread.set(Thread.currentThread());
                outcomeStarted.countDown();
                service.recordAuditDeliveryOutcome(accountId, clusterId, 1L, ts, true, null);
            });

            assertTrue(outcomeStarted.await(2, TimeUnit.SECONDS));
            awaitBlockedOrDone(outcomeThread, outcome);
            assertFalse(outcome.isDone(), "outcome must wait while holding lock owns the cluster");

            releaseLock.countDown();
            holdingLock.get(2, TimeUnit.SECONDS);
            outcome.get(2, TimeUnit.SECONDS);

            assertEquals(ts, cluster.getLastSuccessfulDeliveryTime());
            verify(clusterBackend).putForAccount(accountId, clusterId, cluster);
        }
    }

    @Test
    void modifyClusterIamRolesRejectsMalformedRoleArnWithoutChangingTheCluster() {
        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier("c1");
        cluster.setIamRoleArns(List.of("arn:aws:iam::111111111111:role/keep"));
        when(clusterBackend.get("c1")).thenReturn(Optional.of(cluster));

        AwsException ex = assertThrows(AwsException.class, () ->
                service.modifyClusterIamRoles("c1", List.of("not-an-arn"), List.of()));

        assertEquals("InvalidParameterValue", ex.getErrorCode());
        assertEquals(List.of("arn:aws:iam::111111111111:role/keep"), cluster.getIamRoleArns());
        verify(proxyManager, never()).updateIamRoles(any(), any(), any());
    }

    @Test
    void modifyClusterIamRolesRejectsNonRoleArn() {
        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier("c1");
        when(clusterBackend.get("c1")).thenReturn(Optional.of(cluster));

        AwsException ex = assertThrows(AwsException.class, () ->
                service.modifyClusterIamRoles("c1", List.of("arn:aws:iam::111111111111:user/bob"), List.of()));

        assertEquals("InvalidParameterValue", ex.getErrorCode());
    }

    @Test
    void modifyClusterIamRolesNotFound() {
        when(clusterBackend.get("missing")).thenReturn(Optional.empty());

        AwsException ex = assertThrows(AwsException.class, () ->
                service.modifyClusterIamRoles("missing", List.of(), List.of()));

        assertEquals("ClusterNotFound", ex.getErrorCode());
    }

    @Test
    void enableLoggingRequiresBucketName() {
        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier("my-cluster");
        when(clusterBackend.get("my-cluster")).thenReturn(Optional.of(cluster));

        assertThrows(AwsException.class, () -> service.enableLogging("my-cluster", null, null, null, null));
    }

    @Test
    void enableLoggingCloudWatchDoesNotRequireBucketName() {
        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier("my-cluster");
        when(clusterBackend.get("my-cluster")).thenReturn(Optional.of(cluster));

        Cluster result = service.enableLogging("my-cluster", null, null, "cloudwatch", List.of("connectionlog"));
        assertTrue(result.isLoggingEnabled());
        assertEquals("cloudwatch", result.getLoggingDestinationType());
        assertEquals(List.of("connectionlog"), result.getLoggingExports());
    }

    @Test
    void enableLoggingDropsBucketNameWhenDestinationIsCloudWatch() {
        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier("my-cluster");
        when(clusterBackend.get("my-cluster")).thenReturn(Optional.of(cluster));

        Cluster result = service.enableLogging("my-cluster", "my-bucket", "prefix", "cloudwatch", List.of("connectionlog"));
        assertTrue(result.isLoggingEnabled());
        assertEquals("cloudwatch", result.getLoggingDestinationType());
        assertNull(result.getLoggingBucketName());
        assertNull(result.getLoggingS3KeyPrefix());
    }

    @Test
    void enableLoggingS3TableDoesNotRequireBucketName() {
        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier("my-cluster");
        when(clusterBackend.get("my-cluster")).thenReturn(Optional.of(cluster));

        Cluster result = service.enableLogging("my-cluster", null, null, "s3table", null, "my-kms-key", "account");
        assertTrue(result.isLoggingEnabled());
        assertEquals("s3table", result.getLoggingDestinationType());
        assertNull(result.getLoggingBucketName());
        assertEquals("my-kms-key", result.getLoggingS3TableKmsKeyId());
        assertEquals("account", result.getLoggingS3TableGranularity());
    }

    @Test
    void enableLoggingRejectsInvalidS3TableGranularity() {
        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier("my-cluster");
        when(clusterBackend.get("my-cluster")).thenReturn(Optional.of(cluster));

        AwsException ex = assertThrows(AwsException.class,
                () -> service.enableLogging("my-cluster", null, null, "s3table", null, null, "daily"));

        assertEquals("InvalidParameterValue", ex.getErrorCode());
        assertFalse(cluster.isLoggingEnabled());
    }

    @Test
    void enableLoggingRejectsS3TableSettingsForOtherDestinations() {
        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier("my-cluster");
        when(clusterBackend.get("my-cluster")).thenReturn(Optional.of(cluster));

        AwsException ex = assertThrows(AwsException.class,
                () -> service.enableLogging("my-cluster", null, null, "s3", null, null, "cluster"));

        assertEquals("InvalidParameterCombination", ex.getErrorCode());
        assertFalse(cluster.isLoggingEnabled());
    }

    @Test
    void disableLoggingClearsS3TableFields() {
        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier("my-cluster");
        cluster.setLoggingEnabled(true);
        cluster.setLoggingDestinationType("s3table");
        cluster.setLoggingS3TableKmsKeyId("my-kms-key");
        cluster.setLoggingS3TableGranularity("account");
        when(clusterBackend.get("my-cluster")).thenReturn(Optional.of(cluster));

        Cluster result = service.disableLogging("my-cluster");
        assertFalse(result.isLoggingEnabled());
        assertNull(result.getLoggingDestinationType());
        assertNull(result.getLoggingS3TableKmsKeyId());
        assertNull(result.getLoggingS3TableGranularity());
    }

    @Test
    void createClusterAssignsDefaultParameterGroup() {
        when(clusterBackend.get(anyString())).thenReturn(Optional.empty());
        when(cm.start(any(), any(), any(), any())).thenReturn(new RedshiftContainerHandle("c1", "my-cluster", "localhost", 5432));

        Cluster cluster = service.createCluster("my-cluster", "dc2.large", "admin", "password123");
        assertEquals("default.redshift-1.0", cluster.getClusterParameterGroupName());
    }

    @Test
    void modifyClusterStoresMultiAZ() {
        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier("my-cluster");
        when(clusterBackend.get("my-cluster")).thenReturn(Optional.of(cluster));

        assertTrue(service.modifyCluster("my-cluster", null, null, null, null, null, true).isMultiAZ());
    }

    @Test
    void describeDefaultParameterGroupIsSynthesized() {
        when(parameterGroupBackend.get(regionalKey("default.redshift-1.0"))).thenReturn(Optional.empty());

        List<ClusterParameterGroup> groups = service.describeClusterParameterGroups("default.redshift-1.0");
        assertEquals(1, groups.size());
        assertEquals("default.redshift-1.0", groups.get(0).getParameterGroupName());
    }

    @Test
    void enableLoggingNotFound() {
        when(clusterBackend.get("missing")).thenReturn(Optional.empty());

        assertThrows(AwsException.class, () -> service.enableLogging("missing", "my-bucket", null, null, null));
    }

    @Test
    void disableLoggingClearsConfig() {
        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier("my-cluster");
        cluster.setLoggingEnabled(true);
        cluster.setLoggingBucketName("my-bucket");
        cluster.setLoggingS3KeyPrefix("logs/");
        cluster.setLastSuccessfulDeliveryTime(Instant.parse("2026-11-06T15:30:00Z"));
        cluster.setLastFailureTime(Instant.parse("2026-11-06T15:31:00Z"));
        cluster.setLastFailureMessage("failed");
        when(clusterBackend.get("my-cluster")).thenReturn(Optional.of(cluster));

        Cluster result = service.disableLogging("my-cluster");

        assertFalse(result.isLoggingEnabled());
        assertNull(result.getLoggingBucketName());
        assertNull(result.getLoggingS3KeyPrefix());
        assertNull(result.getLastSuccessfulDeliveryTime());
        assertNull(result.getLastFailureTime());
        assertNull(result.getLastFailureMessage());
        verify(clusterBackend).put(eq("my-cluster"), any(Cluster.class));
        verify(clusterBackend).flush();
    }

    @Test
    void disableLoggingNotFound() {
        when(clusterBackend.get("missing")).thenReturn(Optional.empty());

        assertThrows(AwsException.class, () -> service.disableLogging("missing"));
    }

    @Test
    void describeSnapshots() {
        Snapshot s = new Snapshot("snap-1", "my-cluster", "available", 5439, "admin");
        when(snapshotBackend.get("snap-1")).thenReturn(Optional.of(s));

        List<Snapshot> list = service.describeSnapshots("snap-1");
        assertEquals(1, list.size());
        assertEquals("snap-1", list.get(0).getSnapshotIdentifier());
    }

    @Test
    void describeSnapshotsNotFound() {
        when(snapshotBackend.get("missing-snap")).thenReturn(Optional.empty());

        assertThrows(AwsException.class, () -> service.describeSnapshots("missing-snap"));
    }

    @Test
    void deleteSnapshot() {
        Snapshot s = new Snapshot("snap-1", "my-cluster", "available", 5439, "admin");
        s.setSqlDump(dumpPath("snap-1"));
        when(snapshotBackend.get("snap-1")).thenReturn(Optional.of(s));

        Snapshot deleted = service.deleteSnapshot("snap-1");
        assertNotNull(deleted);
        assertEquals("deleted", deleted.getStatus());
        verify(snapshotBackend).delete("snap-1");
        verify(snapshotBackend).flush();
    }

    @Test
    void deleteSnapshotNotFound() {
        when(snapshotBackend.get("missing-snap")).thenReturn(Optional.empty());

        assertThrows(AwsException.class, () -> service.deleteSnapshot("missing-snap"));
    }

    @Test
    void snapshotRestoreCanManagePasswordAndStoreSubnetGroup() throws Exception {
        useStatefulClusterStorage();
        Snapshot snapshot = new Snapshot("managed-backup", "deleted-source", "available", 5439, "admin");
        snapshot.setMasterPassword("Original123");
        snapshot.setSqlDump(dumpPath("managed-backup"));
        when(snapshotBackend.get("managed-backup")).thenReturn(Optional.of(snapshot));
        when(cm.start("111111111111", "restored-managed", "admin", "Original123"))
                .thenReturn(new RedshiftContainerHandle("restored", "restored-managed", "localhost", 5432));
        Secret secret = new Secret();
        secret.setArn("arn:aws:secretsmanager:us-east-1:111111111111:secret:restored-managed");
        when(secretsManagerService.createSecret(eq("redshift/restored-managed"), anyString(), isNull(),
                anyString(), eq("alias/restore-key"), anyList(), eq("redshift"), eq("us-east-1"))).thenReturn(secret);

        when(subnetGroupBackend.get(regionalKey("restore-subnets"))).thenReturn(Optional.of(
                new ClusterSubnetGroup("restore-subnets", "d", "vpc-1", List.of("subnet-1"))));

        Cluster cluster = service.restoreFromClusterSnapshot("restored-managed", "managed-backup", "ra3.large",
                "restore-subnets", true, "alias/restore-key", "us-east-1");

        assertEquals("restore-subnets", cluster.getClusterSubnetGroupName());
        assertEquals(secret.getArn(), cluster.getMasterPasswordSecretArn());
        assertFalse("Original123".equals(cluster.getMasterPassword()));
        ArgumentCaptor<String> secretValue = ArgumentCaptor.forClass(String.class);
        verify(secretsManagerService).createSecret(eq("redshift/restored-managed"), secretValue.capture(), isNull(),
                anyString(), eq("alias/restore-key"), anyList(), eq("redshift"), eq("us-east-1"));
        assertEquals(cluster.getMasterPassword(), JacksonConfig.jsonMapper().readTree(secretValue.getValue()).path("password").asString());
        verify(cm).alterUserPassword("111111111111", "restored-managed", "admin", cluster.getMasterPassword());
    }

    @Test
    void snapshotRestoreRefusesASubnetGroupThatDoesNotExistAndLeavesNoCluster() {
        useStatefulClusterStorage();
        Snapshot snapshot = new Snapshot("backup", "deleted-source", "available", 5439, "admin");
        snapshot.setMasterPassword("Original123");
        when(snapshotBackend.get("backup")).thenReturn(Optional.of(snapshot));
        when(cm.start("111111111111", "restored", "admin", "Original123"))
                .thenReturn(new RedshiftContainerHandle("restored", "restored", "localhost", 5432));
        when(subnetGroupBackend.get(regionalKey("deleted-subnets"))).thenReturn(Optional.empty());

        AwsException refused = assertThrows(AwsException.class, () -> service.restoreFromClusterSnapshot("restored",
                "backup", "ra3.large", "deleted-subnets", false, null, "us-east-1"));

        assertEquals("ClusterSubnetGroupNotFoundFault", refused.getErrorCode());
        assertTrue(service.describeClusters(null).isEmpty());
        assertTrue(service.getSnapshot("backup").isPresent());
    }

    @Test
    void managedSnapshotRestoreCleansUpWhenSecretCreationFails() {
        useStatefulClusterStorage();
        Snapshot snapshot = new Snapshot("managed-backup", "deleted-source", "available", 5439, "admin");
        snapshot.setMasterPassword("Original123");
        when(snapshotBackend.get("managed-backup")).thenReturn(Optional.of(snapshot));
        when(cm.start("111111111111", "restored-managed", "admin", "Original123"))
                .thenReturn(new RedshiftContainerHandle("restored", "restored-managed", "localhost", 5432));
        when(secretsManagerService.createSecret(eq("redshift/restored-managed"), anyString(), isNull(),
                anyString(), isNull(), anyList(), eq("redshift"), eq("us-east-1")))
                .thenThrow(new AwsException("InternalFailure", "secret storage failed", 500));

        assertThrows(AwsException.class, () -> service.restoreFromClusterSnapshot("restored-managed", "managed-backup",
                "ra3.large", null, true, null, "us-east-1"));

        verify(cm).stop("111111111111", "restored-managed");
        assertTrue(service.describeClusters(null).isEmpty());
        assertTrue(service.getSnapshot("managed-backup").isPresent());
    }

    private void useStatefulClusterStorage() {
        Map<String, Cluster> stored = new HashMap<>();
        when(clusterBackend.get(anyString())).thenAnswer(invocation -> Optional.ofNullable(stored.get(invocation.getArgument(0))));
        when(clusterBackend.scan(any())).thenAnswer(invocation -> new ArrayList<>(stored.values()));
        doAnswer(invocation -> {
            stored.put(invocation.getArgument(0), invocation.getArgument(1));
            return null;
        }).when(clusterBackend).put(anyString(), any(Cluster.class));
        doAnswer(invocation -> {
            stored.remove(invocation.getArgument(0));
            return null;
        }).when(clusterBackend).delete(anyString());
    }

    @Test
    void restoreFromClusterSnapshot() {
        Cluster sourceCluster = new Cluster();
        sourceCluster.setClusterIdentifier("source-cluster");
        sourceCluster.setMasterPassword("password123");

        Snapshot snapshot = new Snapshot("my-snapshot", "source-cluster", "available", 5439, "admin");
        snapshot.setSqlDump(dumpPath("my-snapshot"));
        when(clusterBackend.get("restored-cluster")).thenReturn(Optional.empty());
        when(clusterBackend.get("source-cluster")).thenReturn(Optional.of(sourceCluster));
        when(snapshotBackend.get("my-snapshot")).thenReturn(Optional.of(snapshot));
        when(cm.start(eq("111111111111"), eq("restored-cluster"), eq("admin"), eq("password123")))
                .thenReturn(new RedshiftContainerHandle("c-new", "restored-cluster", "localhost", 5432));
        doNothing().when(cm).restoreSnapshot(eq("111111111111"), eq("restored-cluster"), eq("admin"), any(Path.class));

        Cluster cluster = service.restoreFromClusterSnapshot("restored-cluster", "my-snapshot", "dc2.large");
        assertNotNull(cluster);
        assertEquals("restored-cluster", cluster.getClusterIdentifier());
        assertEquals("available", cluster.getClusterStatus());
        assertEquals("admin", cluster.getMasterUsername());
        assertEquals("password123", cluster.getMasterPassword());
        assertEquals("dc2.large", cluster.getNodeType());
        assertEquals("localhost", cluster.getEndpoint().getAddress());

        // Restore must use the source cluster's actual password, not a hardcoded one
        verify(cm).start("111111111111", "restored-cluster", "admin", "password123");
        verify(cm).restoreSnapshot(eq("111111111111"), eq("restored-cluster"), eq("admin"), any(Path.class));
        verify(clusterBackend, times(2)).put(eq("restored-cluster"), any(Cluster.class));
        verify(clusterBackend, times(2)).flush();
    }

    @Test
    void restoreFromClusterSnapshotUsesStoredPasswordAfterSourceClusterDeleted() {
        Snapshot snapshot = new Snapshot("my-snapshot", "deleted-source", "available", 5439, "admin");
        snapshot.setMasterPassword("original-secret");
        snapshot.setSqlDump(dumpPath("my-snapshot"));
        when(clusterBackend.get("restored-cluster")).thenReturn(Optional.empty());
        // Source cluster no longer exists, but the snapshot itself still carries the original password
        when(clusterBackend.get("deleted-source")).thenReturn(Optional.empty());
        when(snapshotBackend.get("my-snapshot")).thenReturn(Optional.of(snapshot));
        when(cm.start(eq("111111111111"), eq("restored-cluster"), eq("admin"), eq("original-secret")))
                .thenReturn(new RedshiftContainerHandle("c-new", "restored-cluster", "localhost", 5432));
        doNothing().when(cm).restoreSnapshot(eq("111111111111"), eq("restored-cluster"), eq("admin"), any(Path.class));

        Cluster cluster = service.restoreFromClusterSnapshot("restored-cluster", "my-snapshot", "dc2.large");
        assertEquals("original-secret", cluster.getMasterPassword());
        verify(cm).start("111111111111", "restored-cluster", "admin", "original-secret");
    }

    @Test
    void restoreFromClusterSnapshotFallsBackToAdminWhenSourceClusterGone() {
        Snapshot snapshot = new Snapshot("my-snapshot", "deleted-source", "available", 5439, "admin");
        snapshot.setSqlDump(dumpPath("my-snapshot"));
        when(clusterBackend.get("restored-cluster")).thenReturn(Optional.empty());
        when(clusterBackend.get("deleted-source")).thenReturn(Optional.empty());
        when(snapshotBackend.get("my-snapshot")).thenReturn(Optional.of(snapshot));
        when(cm.start(eq("111111111111"), eq("restored-cluster"), eq("admin"), eq("admin")))
                .thenReturn(new RedshiftContainerHandle("c-new", "restored-cluster", "localhost", 5432));
        doNothing().when(cm).restoreSnapshot(eq("111111111111"), eq("restored-cluster"), eq("admin"), any(Path.class));

        Cluster cluster = service.restoreFromClusterSnapshot("restored-cluster", "my-snapshot", "dc2.large");
        assertEquals("admin", cluster.getMasterPassword());
        verify(cm).start("111111111111", "restored-cluster", "admin", "admin");
    }

    @Test
    void restoreFromClusterSnapshotAlreadyExists() {
        when(clusterBackend.get("existing-cluster")).thenReturn(Optional.of(new Cluster()));

        assertThrows(AwsException.class, () ->
                service.restoreFromClusterSnapshot("existing-cluster", "my-snapshot"));
    }

    @Test
    void restoreFromClusterSnapshotNotFound() {
        when(clusterBackend.get("new-cluster")).thenReturn(Optional.empty());
        when(snapshotBackend.get("missing-snapshot")).thenReturn(Optional.empty());

        assertThrows(AwsException.class, () ->
                service.restoreFromClusterSnapshot("new-cluster", "missing-snapshot"));
    }

    @Test
    void restoreFromClusterSnapshotFailure() {
        Snapshot snapshot = new Snapshot("my-snapshot", "source-cluster", "available", 5439, "admin", dumpPath("my-snapshot"));
        when(clusterBackend.get("failed-cluster")).thenReturn(Optional.empty());
        when(snapshotBackend.get("my-snapshot")).thenReturn(Optional.of(snapshot));
        when(cm.start(any(), any(), any(), any())).thenThrow(new RuntimeException("Docker error"));

        assertThrows(AwsException.class, () ->
                service.restoreFromClusterSnapshot("failed-cluster", "my-snapshot"));
    }

    @Test
    void restoreFromClusterSnapshotRejectsUntrustedDumpPathBeforeProvisioning() {
        // A dump path persisted outside the account dir (e.g. by pre-validation code) must be
        // rejected up front: no cluster record, no container.
        Snapshot snapshot = new Snapshot("my-snapshot", "source-cluster", "available", 5439, "admin", "/etc/shadow");
        when(clusterBackend.get("restored-cluster")).thenReturn(Optional.empty());
        when(snapshotBackend.get("my-snapshot")).thenReturn(Optional.of(snapshot));

        AwsException ex = assertThrows(AwsException.class, () ->
                service.restoreFromClusterSnapshot("restored-cluster", "my-snapshot", "dc2.large"));
        assertEquals("InvalidParameterValue", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
        verify(cm, never()).start(any(), any(), any(), any());
        verify(cm, never()).restoreSnapshot(any(), any(), any(), any());
        verify(clusterBackend, never()).put(anyString(), any(Cluster.class));
    }

    @Test
    void deleteClusterStopsTheProxyAndReleasesThePort() {
        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier("c1");
        cluster.setProxyPort(7105);
        when(clusterBackend.get("c1")).thenReturn(Optional.of(cluster));
        when(clusterBackend.accountId()).thenReturn("111111111111");

        service.deleteCluster("c1");

        verify(proxyManager).stopProxy("111111111111:c1");
    }

    @Test
    void modifyClusterPasswordUpdatesTheProxySnapshot() {
        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier("c1");
        cluster.setMasterUsername("admin");
        cluster.setMasterPassword("old");
        when(clusterBackend.get("c1")).thenReturn(Optional.of(cluster));
        when(clusterBackend.accountId()).thenReturn("111111111111");

        service.modifyCluster("c1", null, null, "NewSecret1", null, null);

        verify(proxyManager).updateMasterPassword("111111111111:c1", "NewSecret1");
    }

    @Test
    void restoreFromSnapshotStartsAProxyForTheNewCluster() {
        Snapshot snap = new Snapshot();
        snap.setSnapshotIdentifier("s1");
        snap.setClusterIdentifier("src");
        snap.setMasterUsername("admin");
        snap.setMasterPassword("Secret123");
        snap.setSqlDump(null);
        when(snapshotBackend.get("s1")).thenReturn(Optional.of(snap));
        when(clusterBackend.get("restored")).thenReturn(Optional.empty());
        when(clusterBackend.accountId()).thenReturn("111111111111");
        RedshiftContainerHandle handle = mock(RedshiftContainerHandle.class);
        when(handle.getHost()).thenReturn("172.17.0.10");
        when(handle.getPort()).thenReturn(32810);
        when(cm.start(eq("111111111111"), eq("restored"), eq("admin"), eq("Secret123"))).thenReturn(handle);

        Cluster restored = service.restoreFromClusterSnapshot("restored", "s1");

        assertEquals("localhost", restored.getEndpoint().getAddress());
        assertEquals(restored.getEndpoint().getPort(), restored.getProxyPort());
        verify(proxyManager).startProxy(eq("111111111111:restored"), anyInt(),
                eq("172.17.0.10"), eq(32810), eq("localhost"),
                eq("admin"), eq("Secret123"), eq("dev"), any(), any(), isNull(), any());
    }

    @Test
    void createClusterParameterGroup() {
        when(parameterGroupBackend.get(regionalKey("my-pg"))).thenReturn(Optional.empty());

        ClusterParameterGroup pg = service.createClusterParameterGroup("my-pg", "redshift-1.0", "custom pg");
        assertNotNull(pg);
        assertEquals("my-pg", pg.getParameterGroupName());
        assertEquals("redshift-1.0", pg.getParameterGroupFamily());
        assertEquals("custom pg", pg.getDescription());
        verify(parameterGroupBackend).put(eq(regionalKey("my-pg")), any(ClusterParameterGroup.class));
        verify(parameterGroupBackend).flush();
    }

    @Test
    void createClusterParameterGroupAlreadyExists() {
        when(parameterGroupBackend.get(regionalKey("my-pg"))).thenReturn(Optional.of(new ClusterParameterGroup()));

        assertThrows(AwsException.class, () ->
                service.createClusterParameterGroup("my-pg", "redshift-1.0", "custom pg"));
    }

    @Test
    void describeClusterParameterGroups() {
        ClusterParameterGroup pg = new ClusterParameterGroup("my-pg", "redshift-1.0", "custom pg");
        when(parameterGroupBackend.get(regionalKey("my-pg"))).thenReturn(Optional.of(pg));

        List<ClusterParameterGroup> list = service.describeClusterParameterGroups("my-pg");
        assertEquals(1, list.size());
        assertEquals("my-pg", list.get(0).getParameterGroupName());
    }

    @Test
    void describeClusterParameterGroupsNotFound() {
        when(parameterGroupBackend.get(regionalKey("missing-pg"))).thenReturn(Optional.empty());

        assertThrows(AwsException.class, () ->
                service.describeClusterParameterGroups("missing-pg"));
    }

    @Test
    void deleteClusterParameterGroup() {
        ClusterParameterGroup pg = new ClusterParameterGroup("my-pg", "redshift-1.0", "custom pg");
        when(parameterGroupBackend.get(regionalKey("my-pg"))).thenReturn(Optional.of(pg));

        ClusterParameterGroup deleted = service.deleteClusterParameterGroup("my-pg");
        assertNotNull(deleted);
        assertEquals("my-pg", deleted.getParameterGroupName());
        verify(parameterGroupBackend).delete(regionalKey("my-pg"));
        verify(parameterGroupBackend).flush();
    }

    @Test
    void deleteClusterParameterGroupNotFound() {
        when(parameterGroupBackend.get(regionalKey("missing-pg"))).thenReturn(Optional.empty());

        assertThrows(AwsException.class, () ->
                service.deleteClusterParameterGroup("missing-pg"));
    }

    @Test
    void modifyClusterParameterGroup() {
        ClusterParameterGroup group = new ClusterParameterGroup("my-pg", "redshift-1.0", "custom pg");
        when(parameterGroupBackend.get(regionalKey("my-pg"))).thenReturn(Optional.of(group));

        ClusterParameterGroup updated = service.modifyClusterParameterGroup("my-pg",
                List.of(new Parameter("max_cursor_result_set_size", "1000")));

        assertEquals("1000", updated.getParameters().stream()
                .filter(p -> "max_cursor_result_set_size".equals(p.getParameterName()))
                .findFirst().orElseThrow().getParameterValue());
        verify(parameterGroupBackend).put(eq(regionalKey("my-pg")), any(ClusterParameterGroup.class));
        verify(parameterGroupBackend).flush();
    }

    @Test
    void modifyClusterParameterGroupAppendsUnknownParameter() {
        ClusterParameterGroup group = new ClusterParameterGroup("my-pg", "redshift-1.0", "custom pg");
        when(parameterGroupBackend.get(regionalKey("my-pg"))).thenReturn(Optional.of(group));

        ClusterParameterGroup updated = service.modifyClusterParameterGroup("my-pg",
                List.of(new Parameter("statement_timeout", "5000")));

        assertTrue(updated.getParameters().stream()
                .anyMatch(p -> "statement_timeout".equals(p.getParameterName()) && "5000".equals(p.getParameterValue())));
    }

    @Test
    void modifyClusterParameterGroupNotFound() {
        when(parameterGroupBackend.get(regionalKey("missing"))).thenReturn(Optional.empty());

        assertThrows(AwsException.class, () ->
                service.modifyClusterParameterGroup("missing", List.of(new Parameter("x", "y"))));
    }

    @Test
    void describeClusterParametersReturnsStoredValues() {
        ClusterParameterGroup group = new ClusterParameterGroup("my-pg", "redshift-1.0", "custom pg");
        group.setParameters(new ArrayList<>(List.of(new Parameter("statement_timeout", "5000"))));
        when(parameterGroupBackend.get(regionalKey("my-pg"))).thenReturn(Optional.of(group));

        List<Parameter> params = service.describeClusterParameters("my-pg");

        assertEquals(1, params.size());
        assertEquals("statement_timeout", params.get(0).getParameterName());
        assertEquals("5000", params.get(0).getParameterValue());
    }

    @Test
    void modifyClusterParameterGroupPreservesMetadata() {
        ClusterParameterGroup group = new ClusterParameterGroup("my-pg", "redshift-1.0", "custom pg");
        when(parameterGroupBackend.get(regionalKey("my-pg"))).thenReturn(Optional.of(group));

        // Modify using 2-arg constructor (only name and value) - should preserve description and dataType
        ClusterParameterGroup updated = service.modifyClusterParameterGroup("my-pg",
                List.of(new Parameter("max_cursor_result_set_size", "1000")));

        Parameter modified = updated.getParameters().stream()
                .filter(p -> "max_cursor_result_set_size".equals(p.getParameterName()))
                .findFirst().orElseThrow();
        assertEquals("1000", modified.getParameterValue());
        assertEquals("Maximum cursor result set size", modified.getDescription());
        assertEquals("integer", modified.getDataType());
    }

    @Test
    void resetClusterParameterGroupRestoresOnlySelectedDefaults() {
        ClusterParameterGroup group = new ClusterParameterGroup("reset-pg", "redshift-1.0", "description");
        when(parameterGroupBackend.get(regionalKey("reset-pg"))).thenReturn(Optional.of(group));
        service.modifyClusterParameterGroup("reset-pg", List.of(
                new Parameter("max_cursor_result_set_size", "1000"),
                new Parameter("wlm_json_configuration", "custom")));

        service.resetClusterParameterGroup("reset-pg", false, List.of("max_cursor_result_set_size"));

        List<Parameter> parameters = service.describeClusterParameters("reset-pg");
        assertEquals("0", parameters.get(0).getParameterValue());
        assertEquals("engine-default", parameters.get(0).getSource());
        assertEquals("integer", parameters.get(0).getDataType());
        assertEquals("false", parameters.get(1).getParameterValue());
        assertEquals("custom", parameters.get(2).getParameterValue());
        assertEquals("user", parameters.get(2).getSource());
        verify(parameterGroupBackend, times(2)).flush();
    }

    @Test
    void resetAllClusterParametersDropsOverridesOutsideDefaultCatalog() {
        ClusterParameterGroup group = new ClusterParameterGroup("reset-pg", "redshift-1.0", "description");
        group.getTags().put("owner", "analytics");
        when(parameterGroupBackend.get(regionalKey("reset-pg"))).thenReturn(Optional.of(group));
        service.modifyClusterParameterGroup("reset-pg", List.of(
                new Parameter("max_cursor_result_set_size", "1000"), new Parameter("custom_parameter", "value")));

        service.resetClusterParameterGroup("reset-pg", true, List.of());

        List<Parameter> parameters = service.describeClusterParameters("reset-pg");
        assertEquals(3, parameters.size());
        assertEquals("0", parameters.get(0).getParameterValue());
        assertEquals("false", parameters.get(1).getParameterValue());
        assertEquals("{}", parameters.get(2).getParameterValue());
        assertTrue(parameters.stream().allMatch(parameter -> "engine-default".equals(parameter.getSource())));
        assertEquals("analytics", group.getTags().get("owner"));
        assertEquals("description", group.getDescription());
    }

    @Test
    void resetClusterParametersValidatesEveryNameBeforeMutating() {
        ClusterParameterGroup group = new ClusterParameterGroup("reset-pg", "redshift-1.0", "description");
        group.getParameters().get(0).setParameterValue("1000");
        when(parameterGroupBackend.get(regionalKey("reset-pg"))).thenReturn(Optional.of(group));

        AwsException failure = assertThrows(AwsException.class, () -> service.resetClusterParameterGroup(
                "reset-pg", false, List.of("max_cursor_result_set_size", "missing")));

        assertEquals("InvalidParameterValue", failure.getErrorCode());
        assertEquals("1000", group.getParameters().get(0).getParameterValue());
        verify(parameterGroupBackend, never()).put(anyString(), any());
        verify(parameterGroupBackend, never()).flush();
    }

    @Test
    void resetClusterParameterGroupRejectsMissingGroup() {
        AwsException failure = assertThrows(AwsException.class,
                () -> service.resetClusterParameterGroup("missing", true, List.of()));

        assertEquals("ClusterParameterGroupNotFound", failure.getErrorCode());
        assertEquals(404, failure.getHttpStatus());
    }

    @Test
    void resetClusterParameterGroupRejectsDefaultGroup() {
        AwsException failure = assertThrows(AwsException.class, () -> service.resetClusterParameterGroup(
                RedshiftService.DEFAULT_PARAMETER_GROUP_NAME, true, List.of()));

        assertEquals("InvalidParameterValue", failure.getErrorCode());
        verify(parameterGroupBackend, never()).flush();
    }

    @Test
    void createClusterParameterGroupRejectsReservedDefaultName() {
        AwsException failure = assertThrows(AwsException.class, () -> service.createClusterParameterGroup(
                RedshiftService.DEFAULT_PARAMETER_GROUP_NAME, "redshift-1.0", "custom"));

        assertEquals("InvalidParameterValue", failure.getErrorCode());
        verify(parameterGroupBackend, never()).put(anyString(), any());
        verify(parameterGroupBackend, never()).flush();
    }

    @Test
    void describeLegacyDefaultNamedGroupPreservesStoredParameters() {
        String name = RedshiftService.DEFAULT_PARAMETER_GROUP_NAME;
        ClusterParameterGroup stored = new ClusterParameterGroup(name, "redshift-1.0", "legacy custom group");
        stored.setParameters(List.of(new Parameter("max_cursor_result_set_size", "1000")));
        when(parameterGroupBackend.get(regionalKey(name))).thenReturn(Optional.of(stored));

        assertEquals("legacy custom group", service.describeClusterParameterGroups(name).getFirst().getDescription());
        List<Parameter> parameters = service.describeClusterParameters(name);

        assertEquals(1, parameters.size());
        assertEquals("1000", parameters.getFirst().getParameterValue());
        assertEquals("user", parameters.getFirst().getSource());
        assertEquals("1000", stored.getParameters().getFirst().getParameterValue());
        verify(parameterGroupBackend, never()).flush();
    }

    @Test
    void legacyDefaultNamedGroupCanBeModifiedAndReset() {
        String name = RedshiftService.DEFAULT_PARAMETER_GROUP_NAME;
        ClusterParameterGroup stored = new ClusterParameterGroup(name, "redshift-1.0", "legacy custom group");
        stored.setParameters(List.of(new Parameter("max_cursor_result_set_size", "1000")));
        when(parameterGroupBackend.get(regionalKey(name))).thenReturn(Optional.of(stored));

        service.modifyClusterParameterGroup(name, List.of(new Parameter("max_cursor_result_set_size", "2000")));
        assertEquals("2000", service.describeClusterParameters(name).getFirst().getParameterValue());
        service.resetClusterParameterGroup(name, false, List.of("max_cursor_result_set_size"));

        assertEquals("0", service.describeClusterParameters(name).getFirst().getParameterValue());
        assertEquals("engine-default", service.describeClusterParameters(name).getFirst().getSource());
        assertEquals("legacy custom group", service.describeClusterParameterGroups(name).getFirst().getDescription());
        verify(parameterGroupBackend, times(2)).put(eq(regionalKey(name)), any());
        verify(parameterGroupBackend, times(2)).flush();
    }

    @Test
    void implicitDefaultGroupRemainsReadOnly() {
        String name = RedshiftService.DEFAULT_PARAMETER_GROUP_NAME;

        List<Parameter> parameters = service.describeClusterParameters(name);
        AwsException failure = assertThrows(AwsException.class,
                () -> service.modifyClusterParameterGroup(name, List.of(new Parameter("max_cursor_result_set_size", "2000"))));

        assertEquals("0", parameters.getFirst().getParameterValue());
        assertEquals("engine-default", parameters.getFirst().getSource());
        assertEquals("InvalidParameterValue", failure.getErrorCode());
        verify(parameterGroupBackend, never()).put(anyString(), any());
    }

    @Test
    void resetClusterParameterGroupRequiresNamesUnlessResettingAll() {
        AwsException failure = assertThrows(AwsException.class,
                () -> service.resetClusterParameterGroup("reset-pg", false, List.of()));

        assertEquals("InvalidParameterCombination", failure.getErrorCode());
        verify(parameterGroupBackend, never()).flush();
    }

    @Test
    void resetClusterParameterGroupRejectsConflictingOptions() {
        AwsException failure = assertThrows(AwsException.class, () -> service.resetClusterParameterGroup(
                "reset-pg", true, List.of("max_cursor_result_set_size")));

        assertEquals("InvalidParameterCombination", failure.getErrorCode());
        verify(parameterGroupBackend, never()).flush();
    }

    @Test
    void resetClusterParameterGroupRejectsMoreThanTwentyParameters() {
        AwsException failure = assertThrows(AwsException.class, () -> service.resetClusterParameterGroup(
                "reset-pg", false, Collections.nCopies(21, "max_cursor_result_set_size")));

        assertEquals("InvalidParameterValue", failure.getErrorCode());
        verify(parameterGroupBackend, never()).flush();
    }

    @Test
    void describeLegacyClusterParametersInfersSourceWithoutChangingStoredValues() throws Exception {
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        ClusterParameterGroup group = mapper.readValue("""
                {"parameterGroupName":"legacy", "parameters":[
                    {"parameterName":"max_cursor_result_set_size","parameterValue":"0"},
                    {"parameterName":"wlm_json_configuration","parameterValue":"custom"}
                ]}
                """, ClusterParameterGroup.class);
        when(parameterGroupBackend.get(regionalKey("legacy"))).thenReturn(Optional.of(group));

        List<Parameter> parameters = service.describeClusterParameters("legacy");

        assertEquals("engine-default", parameters.get(0).getSource());
        assertEquals("user", parameters.get(1).getSource());
        assertNull(group.getParameters().get(0).getSource());
    }

    @Test
    void resetSourceSurvivesSerialization() throws Exception {
        ClusterParameterGroup group = new ClusterParameterGroup("reset-pg", "redshift-1.0", "description");
        when(parameterGroupBackend.get(regionalKey("reset-pg"))).thenReturn(Optional.of(group));
        service.modifyClusterParameterGroup("reset-pg", List.of(new Parameter("max_cursor_result_set_size", "0")));
        assertEquals("user", service.describeClusterParameters("reset-pg").getFirst().getSource());
        service.resetClusterParameterGroup("reset-pg", true, List.of());
        ObjectMapper mapper = JacksonConfig.jsonMapper();

        ClusterParameterGroup reloaded = mapper.readValue(mapper.writeValueAsString(group), ClusterParameterGroup.class);

        assertEquals("engine-default", reloaded.getParameters().getFirst().getSource());
        assertEquals("0", reloaded.getParameters().getFirst().getParameterValue());
    }

    @Test
    void availableMetricTargetsListsOnlyAvailableClustersOfEveryAccountWithTheirRegion() {
        Cluster available = new Cluster();
        available.setClusterIdentifier("warehouse");
        available.setClusterStatus("available");
        available.setSnapshotRegion("eu-west-1");
        Cluster otherAccount = new Cluster();
        otherAccount.setClusterIdentifier("warehouse");
        otherAccount.setClusterStatus("available");
        Cluster creating = new Cluster();
        creating.setClusterIdentifier("new");
        creating.setClusterStatus("creating");
        Cluster deleting = new Cluster();
        deleting.setClusterIdentifier("old");
        deleting.setClusterStatus("deleting");
        when(clusterBackend.scanAllAccountEntries(any())).thenReturn(List.of(
                new AccountAwareStorageBackend.AccountEntry<>("111111111111", "warehouse", available),
                new AccountAwareStorageBackend.AccountEntry<>("222222222222", "warehouse", otherAccount),
                new AccountAwareStorageBackend.AccountEntry<>("111111111111", "new", creating),
                new AccountAwareStorageBackend.AccountEntry<>("111111111111", "old", deleting)));

        List<RedshiftMetricTarget> targets = service.availableMetricTargets();

        assertEquals(2, targets.size());
        assertEquals("111111111111", targets.get(0).accountId());
        assertEquals("eu-west-1", targets.get(0).region());
        assertEquals("111111111111:warehouse", targets.get(0).proxyKey());
        assertSame(available, targets.get(0).cluster());
        assertEquals("222222222222", targets.get(1).accountId());
        assertEquals("222222222222:warehouse", targets.get(1).proxyKey());
        assertSame(otherAccount, targets.get(1).cluster());
    }

    @Test
    void createAndListTagsForCluster() {
        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier("my-cluster");
        when(clusterBackend.get("my-cluster")).thenReturn(Optional.of(cluster));

        service.createTags("arn:aws:redshift:us-east-1:111111111111:cluster:my-cluster",
                Map.of("env", "test"));

        assertEquals("test", cluster.getTags().get("env"));
        verify(clusterBackend).put(eq("my-cluster"), any(Cluster.class));
    }

    @Test
    void deleteTagsForCluster() {
        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier("my-cluster");
        cluster.setTags(new LinkedHashMap<>(Map.of("env", "test", "team", "data")));
        when(clusterBackend.get("my-cluster")).thenReturn(Optional.of(cluster));

        service.deleteTags("arn:aws:redshift:us-east-1:111111111111:cluster:my-cluster", List.of("env"));

        assertEquals(Map.of("team", "data"), cluster.getTags());
    }

    @Test
    void storedTagsAreTheTagsOfTheResourceTheWholeArnNamesInItsAccountAndRegionAndTaggingPutsANewMap() {
        String account = "111111111111";
        Cluster cluster = storedCluster("warehouse", "us-east-1");
        cluster.setTags(new LinkedHashMap<>(Map.of("team", "data")));
        Snapshot snapshot = snapshotOf("nightly", "warehouse");
        snapshot.setSnapshotArn("arn:aws:redshift:us-east-1:111111111111:snapshot:warehouse/nightly");
        snapshot.setTags(new LinkedHashMap<>(Map.of("stage", "prod")));
        when(snapshotBackend.getForAccount(account, "nightly")).thenReturn(Optional.of(snapshot));
        ClusterParameterGroup ownGroup = new ClusterParameterGroup();
        ownGroup.setTags(new LinkedHashMap<>(Map.of("owner", "us")));
        when(parameterGroupBackend.getForAccount(account, regionalKey("tuned"))).thenReturn(Optional.of(ownGroup));
        ClusterParameterGroup otherGroup = new ClusterParameterGroup();
        otherGroup.setTags(new LinkedHashMap<>(Map.of("owner", "them")));
        when(parameterGroupBackend.getForAccount("222222222222", regionalKey("tuned")))
                .thenReturn(Optional.of(otherGroup));
        SnapshotSchedule schedule = new SnapshotSchedule();
        schedule.setTags(new LinkedHashMap<>(Map.of("cadence", "daily")));
        when(snapshotScheduleBackend.getForAccount(account, regionalKey("daily"))).thenReturn(Optional.of(schedule));
        Integration integration = new Integration();
        integration.setIntegrationArn("arn:aws:redshift:us-east-1:111111111111:integration:abc");
        integration.setTags(Map.of("feed", "orders"));
        when(integrationBackend.getForAccount(account, "abc")).thenReturn(Optional.of(integration));
        when(events.storedTags(account, "us-east-1", "alerts")).thenReturn(Map.of("route", "ops"));

        assertEquals(Map.of("team", "data"),
                service.storedTags("arn:aws:redshift:us-east-1:111111111111:cluster:warehouse"));
        assertEquals(Map.of("stage", "prod"),
                service.storedTags("arn:aws:redshift:us-east-1:111111111111:snapshot:warehouse/nightly"));
        assertEquals(Map.of("owner", "us"),
                service.storedTags("arn:aws:redshift:us-east-1:111111111111:parametergroup:tuned"));
        assertEquals(Map.of("owner", "them"),
                service.storedTags("arn:aws:redshift:us-east-1:222222222222:parametergroup:tuned"));
        assertEquals(Map.of("cadence", "daily"),
                service.storedTags("arn:aws:redshift:us-east-1:111111111111:snapshotschedule:daily"));
        assertEquals(Map.of("feed", "orders"),
                service.storedTags("arn:aws:redshift:us-east-1:111111111111:integration:abc"));
        assertEquals(Map.of("route", "ops"),
                service.storedTags("arn:aws:redshift:us-east-1:111111111111:eventsubscription:alerts"));
        // Another Region's cluster of that name, another cluster's snapshot, an ARN whose partition is not its Region's
        // and a type Floci keeps no record of hold none.
        assertEquals(Map.of(), service.storedTags("arn:aws:redshift:eu-west-1:111111111111:cluster:warehouse"));
        assertEquals(Map.of(), service.storedTags("arn:aws:redshift:us-east-1:111111111111:snapshot:other/nightly"));
        assertEquals(Map.of(), service.storedTags("arn:aws-cn:redshift:us-east-1:111111111111:cluster:warehouse"));
        assertEquals(Map.of(), service.storedTags("arn:aws:redshift:us-east-1:111111111111:datashare:ns/share"));

        Map<String, String> held = cluster.getTags();
        service.createTags("arn:aws:redshift:us-east-1:111111111111:cluster:warehouse", Map.of("env", "prod"));

        assertNotSame(held, cluster.getTags());
        assertEquals(Map.of("team", "data"), held);
        assertEquals(Map.of("team", "data", "env", "prod"),
                service.storedTags("arn:aws:redshift:us-east-1:111111111111:cluster:warehouse"));
    }

    @Test
    void createTagsRejectsNonArnResourceName() {
        assertThrows(AwsException.class, () ->
                service.createTags("my-cluster", Map.of("env", "test")));
    }

    @Test
    void createTagsRejectsUnknownResourceType() {
        assertThrows(AwsException.class, () ->
                service.createTags("arn:aws:redshift:us-east-1:111111111111:reservednode:foo", Map.of("env", "test")));
    }

    @Test
    void aRegisteredTagStoreServesTheTagCallsOfItsArnType() {
        Map<String, Map<String, String>> stored = new LinkedHashMap<>();
        stored.put("limit-1", new LinkedHashMap<>(Map.of("env", "test")));
        service.registerTagStore("usagelimit", new RedshiftService.TagStore() {
            @Override
            public Map<String, String> tags(String id) {
                return stored.get(id);
            }

            @Override
            public void replaceTags(String id, Map<String, String> tags) {
                stored.put(id, new LinkedHashMap<>(tags));
            }

            @Override
            public Map<String, Map<String, String>> tagsById() {
                return stored;
            }

            @Override
            public Map<String, String> storedTags(String accountId, String region, String id) {
                return "111111111111".equals(accountId) && "us-east-1".equals(region) ? stored.get(id) : null;
            }
        });
        String arn = "arn:aws:redshift:us-east-1:111111111111:usagelimit:limit-1";

        service.createTags(arn, Map.of("team", "data"));
        service.deleteTags(arn, List.of("env"));

        assertEquals(Map.of("team", "data"), stored.get("limit-1"));
        assertEquals(List.of(new RedshiftService.TaggedResource(arn, "usagelimit", "team", "data")),
                service.describeTags(arn, null, null, null));
        assertEquals(List.of(new RedshiftService.TaggedResource(arn, "usagelimit", "team", "data")),
                service.describeTags(null, "usagelimit", null, null));
        assertEquals(Map.of("team", "data"), service.storedTags(arn));
        assertEquals(Map.of(), service.storedTags("arn:aws:redshift:eu-west-1:111111111111:usagelimit:limit-1"));
    }

    @Test
    void describeTagsRejectsEventSubscriptionArnWithoutName() {
        AwsException e = assertThrows(AwsException.class, () ->
                service.describeTags("arn:aws:redshift:us-east-1:111111111111:eventsubscription:", null, null, null));

        assertEquals("InvalidParameterValue", e.getErrorCode());
    }

    @Test
    void describeTagsForSpecificResource() {
        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier("my-cluster");
        cluster.setTags(new LinkedHashMap<>(Map.of("env", "test")));
        when(clusterBackend.get("my-cluster")).thenReturn(Optional.of(cluster));

        List<RedshiftService.TaggedResource> tagged =
                service.describeTags("arn:aws:redshift:us-east-1:111111111111:cluster:my-cluster", null, null, null);

        assertEquals(1, tagged.size());
        assertEquals("cluster", tagged.get(0).resourceType());
        assertEquals("env", tagged.get(0).tagKey());
        assertEquals("test", tagged.get(0).tagValue());
    }

    @Test
    void describeTagsFiltersIndividualTagsWhenScanningClusters() {
        Map<String, String> tags = Map.of("env", "prod", "team", "data");
        assertEquals(Map.of(), describeClusterTags(tags, Map.of("TagValues.member.1", "staging")));
        assertEquals(Map.of("env", "prod"), describeClusterTags(tags, Map.of(
                "TagValues.member.1", "staging", "TagValues.member.2", "prod", "TagKeys.member.1", "env")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " "})
    void describeTagsMatchesExplicitBlankValues(String value) {
        Map<String, String> tags = Map.of("note", value, "env", "prod", "team", "data");
        assertEquals(Map.of("note", value), describeClusterTags(tags, Map.of("TagValues.member.1", value)));
        assertEquals(Map.of("note", value, "env", "prod"), describeClusterTags(tags, Map.of(
                "TagValues.member.1", value, "TagValues.member.2", "prod")));
    }

    private Map<String, String> describeClusterTags(Map<String, String> tags, Map<String, String> filters) {
        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier("analytics");
        cluster.setTags(tags);
        when(clusterBackend.scan(any())).thenReturn(List.of(cluster));
        RedshiftQueryHandler query = new RedshiftQueryHandlerBuilder().service(service)
                .regionResolver(regionResolver).build();
        MultivaluedMap<String, String> params = RedshiftCalls.params("ResourceType", "cluster");
        filters.forEach(params::putSingle);
        String xml = RedshiftCalls.body(query.handle("DescribeTags", params));
        return XmlParser.extractPairs(xml, "Tag", "Key", "Value");
    }

    @Test
    void describeTagsScansAllResourcesOfType() {
        Cluster a = new Cluster();
        a.setClusterIdentifier("cluster-a");
        a.setTags(new LinkedHashMap<>(Map.of("env", "prod")));
        Cluster b = new Cluster();
        b.setClusterIdentifier("cluster-b");
        b.setTags(new LinkedHashMap<>());
        when(clusterBackend.scan(any())).thenReturn(List.of(a, b));
        when(snapshotBackend.scan(any())).thenReturn(List.of());
        when(parameterGroupBackend.scan(any())).thenReturn(List.of());
        when(subnetGroupBackend.scan(any())).thenReturn(List.of());

        List<RedshiftService.TaggedResource> tagged = service.describeTags(null, "cluster", null, null);

        assertEquals(1, tagged.size());
        assertEquals("cluster-a", extractResourceId(tagged.get(0).resourceName()));
    }

    @Test
    void createClusterSubnetGroup() {
        when(subnetGroupBackend.get(regionalKey("my-subnet-group"))).thenReturn(Optional.empty());

        ClusterSubnetGroup group = service.createClusterSubnetGroup(
                "my-subnet-group", "test group", "vpc-123", List.of("subnet-1", "subnet-2"));

        assertEquals("my-subnet-group", group.getClusterSubnetGroupName());
        assertEquals(List.of("subnet-1", "subnet-2"), group.getSubnetIds());
        verify(subnetGroupBackend).put(eq(regionalKey("my-subnet-group")), any(ClusterSubnetGroup.class));
        verify(subnetGroupBackend).flush();
    }

    @Test
    void createClusterSubnetGroupAlreadyExists() {
        when(subnetGroupBackend.get(regionalKey("existing"))).thenReturn(Optional.of(new ClusterSubnetGroup()));

        assertThrows(AwsException.class, () ->
                service.createClusterSubnetGroup("existing", "d", "vpc-1", List.of("subnet-1")));
    }

    /** Two creates of one subnet group name at once: the second waits for the first, then finds the name taken. */
    @Test
    void twoCreatesOfOneSubnetGroupNameCanNotBothSucceed() throws Exception {
        ParkingStore<ClusterSubnetGroup> groups = backedByParkingStore(subnetGroupBackend);

        assertOnlyTheFirstCreateSucceeds(groups,
                () -> service.createClusterSubnetGroup("racy", "d", "vpc-1", List.of("subnet-1")),
                "ClusterSubnetGroupAlreadyExists");

        assertEquals(Set.of(regionalKey("racy")), groups.keys());
    }

    /** As above, for a cluster parameter group. */
    @Test
    void twoCreatesOfOneParameterGroupNameCanNotBothSucceed() throws Exception {
        ParkingStore<ClusterParameterGroup> groups = backedByParkingStore(parameterGroupBackend);

        assertOnlyTheFirstCreateSucceeds(groups,
                () -> service.createClusterParameterGroup("racy", "redshift-1.0", "d"),
                "ClusterParameterGroupAlreadyExists");

        assertEquals(Set.of(regionalKey("racy")), groups.keys());
    }

    /** {@code backend}'s reads, writes and deletes, served by a store a test can hold inside its next write. */
    private static <V> ParkingStore<V> backedByParkingStore(AccountAwareStorageBackend<V> backend) {
        ParkingStore<V> store = new ParkingStore<>();
        when(backend.get(anyString())).thenAnswer(call -> store.get(call.getArgument(0)));
        doAnswer(call -> {
            store.put(call.getArgument(0), call.getArgument(1));
            return null;
        }).when(backend).put(anyString(), any());
        doAnswer(call -> {
            store.delete(call.getArgument(0));
            return null;
        }).when(backend).delete(anyString());
        return store;
    }

    /**
     * A delete of a subnet group that a modify has read and is writing back waits for that write, then deletes it:
     * the group stays deleted rather than being put back by the modify.
     */
    @Test
    void aDeleteOfASubnetGroupWaitsForItsModifyAndTheGroupStaysDeleted() throws Exception {
        ParkingStore<ClusterSubnetGroup> groups = backedByParkingStore(subnetGroupBackend);
        groups.put(regionalKey("racy"), new ClusterSubnetGroup("racy", "d", "vpc-1", List.of("subnet-1")));
        groups.parkNextWrite();

        assertOperationWaitsForParkedStore(groups, () -> service.modifyClusterSubnetGroup("racy", "changed", null),
                () -> service.deleteClusterSubnetGroup("racy"));

        assertEquals(Set.of(), groups.keys());
    }

    /** As above, for a cluster parameter group. */
    @Test
    void aDeleteOfAParameterGroupWaitsForItsModifyAndTheGroupStaysDeleted() throws Exception {
        ParkingStore<ClusterParameterGroup> groups = backedByParkingStore(parameterGroupBackend);
        groups.put(regionalKey("racy"), new ClusterParameterGroup("racy", "redshift-1.0", "d"));
        groups.parkNextWrite();

        assertOperationWaitsForParkedStore(groups, () -> service.modifyClusterParameterGroup("racy",
                List.of(new Parameter("max_cursor_result_set_size", "1000"))),
                () -> service.deleteClusterParameterGroup("racy"));

        assertEquals(Set.of(), groups.keys());
    }

    /**
     * Holds the first {@code create} inside its write, after its check that the name is free, and runs a second one:
     * the second must wait for the first, then answer {@code alreadyExists}.
     */
    private static void assertOnlyTheFirstCreateSucceeds(ParkingStore<?> store, Runnable create, String alreadyExists)
            throws Exception {
        store.parkNextWrite();
        assertOperationWaitsForParkedStore(store, create,
                () -> assertEquals(alreadyExists, assertThrows(AwsException.class, create::run).getErrorCode()));
    }

    @Test
    void describeClusterSubnetGroups() {
        ClusterSubnetGroup group = new ClusterSubnetGroup("my-group", "d", "vpc-1", List.of("subnet-1"));
        when(subnetGroupBackend.get(regionalKey("my-group"))).thenReturn(Optional.of(group));

        List<ClusterSubnetGroup> list = service.describeClusterSubnetGroups("my-group");

        assertEquals(1, list.size());
        assertEquals("my-group", list.get(0).getClusterSubnetGroupName());
    }

    @Test
    void modifyClusterSubnetGroup() {
        ClusterSubnetGroup group = new ClusterSubnetGroup("my-group", "old", "vpc-1", List.of("subnet-1"));
        when(subnetGroupBackend.get(regionalKey("my-group"))).thenReturn(Optional.of(group));

        ClusterSubnetGroup updated = service.modifyClusterSubnetGroup("my-group", "new", List.of("subnet-2", "subnet-3"));

        assertEquals("new", updated.getDescription());
        assertEquals(List.of("subnet-2", "subnet-3"), updated.getSubnetIds());
    }

    @Test
    void deleteClusterSubnetGroup() {
        ClusterSubnetGroup group = new ClusterSubnetGroup("my-group", "d", "vpc-1", List.of("subnet-1"));
        when(subnetGroupBackend.get(regionalKey("my-group"))).thenReturn(Optional.of(group));

        ClusterSubnetGroup deleted = service.deleteClusterSubnetGroup("my-group");

        assertEquals("my-group", deleted.getClusterSubnetGroupName());
        verify(subnetGroupBackend).delete(regionalKey("my-group"));
        verify(subnetGroupBackend).flush();
    }

    @Test
    void deleteClusterSubnetGroupNotFound() {
        when(subnetGroupBackend.get(regionalKey("missing"))).thenReturn(Optional.empty());

        assertThrows(AwsException.class, () -> service.deleteClusterSubnetGroup("missing"));
    }

    /**
     * A snapshot ARN of the caller's names the copy kept in its Region before the snapshot itself, a cluster left open
     * matching any, and what it records as its {@code KmsKeyId} is the key a restore decrypts with. One of another
     * account names that account's snapshot itself alone, taken in the ARN's Region, as a shared restore reads it.
     */
    @Test
    void aSnapshotArnNamesTheCopyInItsRegionFirstAndItsKeyIsWhatItRecords() {
        Snapshot copy = snapshot("c1", "snap", "arn:aws:redshift:eu-west-1:111111111111:snapshot:c1/snap");
        copy.setKmsKeyId("key-copy");
        Snapshot original = snapshot("c1", "snap", "arn:aws:redshift:us-east-1:111111111111:snapshot:c1/snap");
        when(snapshotCopyBackend.getForAccount("111111111111", "eu-west-1::snap")).thenReturn(Optional.of(copy));
        when(snapshotBackend.getForAccount("111111111111", "snap")).thenReturn(Optional.of(original));
        String prefix = "arn:aws:redshift:eu-west-1:111111111111:snapshot:";

        assertEquals(Optional.of(copy), service.findSnapshotAt(prefix + "c1/snap"));
        assertEquals(Optional.of(copy), service.findSnapshotAt(prefix + "*/snap"));
        assertEquals(Optional.of(original), service.findSnapshotAt("arn:aws:redshift:us-east-1:111111111111:snapshot:c1/snap"));
        assertEquals(Optional.empty(), service.findSnapshotAt(prefix + "c2/snap"));
        assertEquals(Optional.empty(), service.findSnapshotAt("arn:aws:redshift:eu-west-1:111111111111:cluster:c1"));
        assertEquals(Optional.empty(), service.findSnapshotAt("arn:aws:redshift-serverless:eu-west-1:111111111111:snapshot/x"));

        RedshiftStoredResourceArns stored = new RedshiftStoredResourceArns(service);
        assertEquals("redshift", stored.namespace());
        assertEquals(Optional.of("key-copy"), stored.recorded(prefix + "*/snap", "KmsKeyId"));
        assertEquals(Optional.empty(), stored.recorded("arn:aws:redshift:us-east-1:111111111111:snapshot:c1/snap", "KmsKeyId"));
        assertEquals(Optional.empty(), stored.recorded(prefix + "c1/snap", "kmsKeyId"));

        // Another account's: its snapshot in the ARN's Region, never the copy it keeps there.
        Snapshot theirs = snapshot("c1", "snap", "arn:aws:redshift:us-east-1:222222222222:snapshot:c1/snap");
        Snapshot theirCopy = snapshot("c1", "snap", "arn:aws:redshift:eu-west-1:222222222222:snapshot:c1/snap");
        theirCopy.setKmsKeyId("key-their-copy");
        when(snapshotCopyBackend.getForAccount("222222222222", "eu-west-1::snap")).thenReturn(Optional.of(theirCopy));
        when(snapshotBackend.getForAccount("222222222222", "snap")).thenReturn(Optional.of(theirs));
        assertEquals(Optional.of(theirs), service.findSnapshotAt("arn:aws:redshift:us-east-1:222222222222:snapshot:c1/snap"));
        assertEquals(Optional.empty(), service.findSnapshotAt("arn:aws:redshift:eu-west-1:222222222222:snapshot:c1/snap"));
        assertEquals(Optional.empty(), stored.recorded("arn:aws:redshift:eu-west-1:222222222222:snapshot:*/snap", "KmsKeyId"));
    }

    private static Snapshot snapshot(String cluster, String identifier, String arn) {
        Snapshot snapshot = new Snapshot();
        snapshot.setClusterIdentifier(cluster);
        snapshot.setSnapshotIdentifier(identifier);
        snapshot.setSnapshotArn(arn);
        return snapshot;
    }

    @Test
    void createsSnapshotCopyGrant() {
        when(snapshotCopyGrantBackend.get(regionalKey("my-grant"))).thenReturn(Optional.empty());

        SnapshotCopyGrant grant = service.createSnapshotCopyGrant("my-grant", "key-abc", Map.of());

        assertEquals("my-grant", grant.getSnapshotCopyGrantName());
        assertEquals("key-abc", grant.getKmsKeyId());
        verify(snapshotCopyGrantBackend).put(eq(regionalKey("my-grant")), any(SnapshotCopyGrant.class));
        verify(snapshotCopyGrantBackend).flush();
    }

    @Test
    void createSnapshotCopyGrantDefaultsKmsKeyId() {
        when(snapshotCopyGrantBackend.get(regionalKey("my-grant"))).thenReturn(Optional.empty());

        SnapshotCopyGrant grant = service.createSnapshotCopyGrant("my-grant", null, Map.of());

        assertEquals("arn:aws:kms:us-east-1:111111111111:alias/aws/redshift", grant.getKmsKeyId());
    }

    @Test
    void createSnapshotCopyGrantStoresTags() {
        when(snapshotCopyGrantBackend.get(regionalKey("my-grant"))).thenReturn(Optional.empty());

        SnapshotCopyGrant grant = service.createSnapshotCopyGrant("my-grant", "key-abc", Map.of("env", "prod"));

        assertEquals(Map.of("env", "prod"), grant.getTags());
    }

    @Test
    void createSnapshotCopyGrantRejectsDuplicateName() {
        when(snapshotCopyGrantBackend.get(regionalKey("existing"))).thenReturn(Optional.of(new SnapshotCopyGrant()));

        AwsException ex = assertThrows(AwsException.class, () ->
                service.createSnapshotCopyGrant("existing", "key-abc", Map.of()));
        assertEquals("SnapshotCopyGrantAlreadyExistsFault", ex.getErrorCode());
        verify(snapshotCopyGrantBackend, never()).put(any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "1grant",                                                          // must start with a letter
            "Grant",                                                           // no uppercase
            "grant--copy",                                                     // no consecutive hyphens
            "grant-",                                                          // no trailing hyphen
            "g123456789012345678901234567890123456789012345678901234567890123" // 64 characters
    })
    void createSnapshotCopyGrantRejectsNamesRedshiftRejects(String name) {
        when(snapshotCopyGrantBackend.get(regionalKey(name))).thenReturn(Optional.empty());

        AwsException ex = assertThrows(AwsException.class, () ->
                service.createSnapshotCopyGrant(name, "key-abc", Map.of()));

        assertEquals("InvalidParameterValue", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
        verify(snapshotCopyGrantBackend, never()).put(any(), any());
        verify(snapshotCopyGrantBackend, never()).flush();
    }

    @Test
    void createSnapshotCopyGrantAcceptsMaximumLengthName() {
        String name = "g12345678901234567890123456789012345678901234567890123456789012";
        assertEquals(63, name.length());
        when(snapshotCopyGrantBackend.get(regionalKey(name))).thenReturn(Optional.empty());

        SnapshotCopyGrant grant = service.createSnapshotCopyGrant(name, "key-abc", Map.of());

        assertEquals(name, grant.getSnapshotCopyGrantName());
        verify(snapshotCopyGrantBackend).put(eq(regionalKey(name)), any(SnapshotCopyGrant.class));
        verify(snapshotCopyGrantBackend).flush();
    }

    @Test
    void describeSnapshotCopyGrantsByName() {
        SnapshotCopyGrant grant = new SnapshotCopyGrant("my-grant", "key-abc");
        when(snapshotCopyGrantBackend.get(regionalKey("my-grant"))).thenReturn(Optional.of(grant));

        List<SnapshotCopyGrant> list = service.describeSnapshotCopyGrants("my-grant", null, null).items();

        assertEquals(1, list.size());
        assertEquals("my-grant", list.get(0).getSnapshotCopyGrantName());
        verify(snapshotCopyGrantBackend, never()).scan(any());
    }

    @Test
    void describeSnapshotCopyGrantsReturnsAllWhenNameOmitted() {
        when(snapshotCopyGrantBackend.scan(any())).thenReturn(List.of(
                new SnapshotCopyGrant("grant-a", "key-a"),
                new SnapshotCopyGrant("grant-b", "key-b")));

        PaginatedResult<SnapshotCopyGrant> page = service.describeSnapshotCopyGrants(null, null, null);

        assertEquals(2, page.items().size());
        assertNull(page.nextToken());
    }

    @Test
    void describeSnapshotCopyGrantsRejectsMissingGrant() {
        when(snapshotCopyGrantBackend.get(regionalKey("missing"))).thenReturn(Optional.empty());

        AwsException ex = assertThrows(AwsException.class,
                () -> service.describeSnapshotCopyGrants("missing", null, null));
        assertEquals("SnapshotCopyGrantNotFoundFault", ex.getErrorCode());
        // DescribeSnapshotCopyGrants documents this fault as 400, not 404.
        assertEquals(400, ex.getHttpStatus());
    }

    @Test
    void describeSnapshotCopyGrantsPagesInNameOrder() {
        // 25 grants created out of order: paging must follow name order, not insertion order.
        List<SnapshotCopyGrant> stored = new ArrayList<>();
        for (int i = 25; i >= 1; i--) {
            stored.add(new SnapshotCopyGrant(String.format("grant-%02d", i), "key-" + i));
        }
        when(snapshotCopyGrantBackend.scan(any())).thenReturn(stored);

        PaginatedResult<SnapshotCopyGrant> first = service.describeSnapshotCopyGrants(null, 20, null);

        assertEquals(20, first.items().size());
        assertEquals("grant-01", first.items().get(0).getSnapshotCopyGrantName());
        assertEquals("grant-20", first.items().get(19).getSnapshotCopyGrantName());
        assertNotNull(first.nextToken());

        PaginatedResult<SnapshotCopyGrant> second =
                service.describeSnapshotCopyGrants(null, 20, first.nextToken());

        assertEquals(5, second.items().size());
        assertEquals("grant-21", second.items().get(0).getSnapshotCopyGrantName());
        assertEquals("grant-25", second.items().get(4).getSnapshotCopyGrantName());
        assertNull(second.nextToken(), "last page must not carry a marker");
    }

    @Test
    void describeSnapshotCopyGrantsRejectsMalformedMarkerNamingMarker() {
        when(snapshotCopyGrantBackend.scan(any())).thenReturn(List.of(new SnapshotCopyGrant("grant-a", "key-a")));

        AwsException ex = assertThrows(AwsException.class,
                () -> service.describeSnapshotCopyGrants(null, null, "!!!"));
        assertEquals("InvalidParameterValue", ex.getErrorCode());
        assertEquals("Invalid Marker.", ex.getMessage());
    }

    @Test
    void describeSnapshotCopyGrantsOmitsMarkerWhenPageExactlyFits() {
        List<SnapshotCopyGrant> stored = new ArrayList<>();
        for (int i = 1; i <= 20; i++) {
            stored.add(new SnapshotCopyGrant(String.format("grant-%02d", i), "key-" + i));
        }
        when(snapshotCopyGrantBackend.scan(any())).thenReturn(stored);

        PaginatedResult<SnapshotCopyGrant> page = service.describeSnapshotCopyGrants(null, 20, null);

        assertEquals(20, page.items().size());
        assertNull(page.nextToken());
    }

    @Test
    void describeSnapshotCopyGrantsRejectsMaxRecordsBelowMinimum() {
        AwsException ex = assertThrows(AwsException.class,
                () -> service.describeSnapshotCopyGrants(null, 19, null));
        assertEquals("InvalidParameterValue", ex.getErrorCode());
        verify(snapshotCopyGrantBackend, never()).scan(any());
    }

    @Test
    void describeSnapshotCopyGrantsRejectsMaxRecordsAboveMaximum() {
        AwsException ex = assertThrows(AwsException.class,
                () -> service.describeSnapshotCopyGrants(null, 101, null));
        assertEquals("InvalidParameterValue", ex.getErrorCode());
    }

    @Test
    void describeSnapshotCopyGrantsAcceptsMarkerAlongsideName() {
        // AWS documents the two as mutually exclusive but models no error, so Floci filters
        // by name and then paginates rather than rejecting the pair.
        SnapshotCopyGrant grant = new SnapshotCopyGrant("my-grant", "key-abc");
        when(snapshotCopyGrantBackend.get(regionalKey("my-grant"))).thenReturn(Optional.of(grant));

        PaginatedResult<SnapshotCopyGrant> page =
                service.describeSnapshotCopyGrants("my-grant", null, null);

        assertEquals(1, page.items().size());
        assertNull(page.nextToken());
    }

    @Test
    void deletesSnapshotCopyGrant() {
        SnapshotCopyGrant grant = new SnapshotCopyGrant("my-grant", "key-abc");
        when(snapshotCopyGrantBackend.get(regionalKey("my-grant"))).thenReturn(Optional.of(grant));

        SnapshotCopyGrant deleted = service.deleteSnapshotCopyGrant("my-grant");

        assertEquals("my-grant", deleted.getSnapshotCopyGrantName());
        verify(snapshotCopyGrantBackend).delete(regionalKey("my-grant"));
        verify(snapshotCopyGrantBackend).flush();
    }

    @Test
    void deleteSnapshotCopyGrantRejectsMissingGrant() {
        when(snapshotCopyGrantBackend.get(regionalKey("missing"))).thenReturn(Optional.empty());

        AwsException ex = assertThrows(AwsException.class, () -> service.deleteSnapshotCopyGrant("missing"));
        assertEquals("SnapshotCopyGrantNotFoundFault", ex.getErrorCode());
        // DeleteSnapshotCopyGrant documents this fault as 400, not 404.
        assertEquals(400, ex.getHttpStatus());
        verify(snapshotCopyGrantBackend, never()).delete(any());
    }

    @Test
    void createTagsOnSnapshotCopyGrant() {
        SnapshotCopyGrant grant = new SnapshotCopyGrant("my-grant", "key-abc");
        when(snapshotCopyGrantBackend.get(regionalKey("my-grant"))).thenReturn(Optional.of(grant));

        service.createTags("arn:aws:redshift:us-east-1:111111111111:snapshotcopygrant:my-grant",
                Map.of("env", "prod"));

        assertEquals(Map.of("env", "prod"),
                service.listTagsForResource("arn:aws:redshift:us-east-1:111111111111:snapshotcopygrant:my-grant"));
    }

    @Test
    void createTagsOnMissingSnapshotCopyGrantIsNotFound() {
        when(snapshotCopyGrantBackend.get(regionalKey("missing"))).thenReturn(Optional.empty());

        AwsException ex = assertThrows(AwsException.class,
                () -> service.createTags("arn:aws:redshift:us-east-1:111111111111:snapshotcopygrant:missing",
                        Map.of("env", "prod")));
        // ResourceNotFoundFault, not the grant-specific fault: CreateTags/DeleteTags/
        // DescribeTags list ResourceNotFoundFault (404) for a missing resource and never
        // list SnapshotCopyGrantNotFoundFault, which the model pins at 400.
        assertEquals("ResourceNotFoundFault", ex.getErrorCode());
        assertEquals(404, ex.getHttpStatus());
    }

    @ParameterizedTest
    @ValueSource(strings = {"cluster:res", "snapshot:res-cluster/res", "parametergroup:res",
            "subnetgroup:res", "snapshotcopygrant:res", "snapshotschedule:res"})
    void tagOperationsRejectForeignPartitionAccountOrRegionArn(String resource) {
        stubLocalTaggableResources();
        String local = "arn:aws:redshift:us-east-1:111111111111:" + resource;
        String foreignAccount = "arn:aws:redshift:us-east-1:222222222222:" + resource;
        String foreignRegion = "arn:aws:redshift:eu-west-1:111111111111:" + resource;
        // Local region and account, wrong partition: only the partition check rejects it.
        String foreignPartition = "arn:aws-cn:redshift:us-east-1:111111111111:" + resource;

        for (String foreign : List.of(foreignAccount, foreignRegion, foreignPartition)) {
            AwsException create = assertThrows(AwsException.class,
                    () -> service.createTags(foreign, Map.of("env", "prod")), foreign);
            assertEquals("ResourceNotFoundFault", create.getErrorCode());
            assertEquals(404, create.getHttpStatus());
            assertThrows(AwsException.class, () -> service.deleteTags(foreign, List.of("keep")), foreign);
            assertThrows(AwsException.class, () -> service.listTagsForResource(foreign), foreign);
            assertThrows(AwsException.class, () -> service.describeTags(foreign, null, null, null), foreign);
        }
        assertEquals(Map.of("keep", "me"), service.listTagsForResource(local),
                "a foreign ARN changed the local resource's tags");

        // Control: the same resource is reachable through the caller's own ARN, so the
        // rejections above are about scope, not a stub that never resolves.
        service.createTags(local, Map.of("env", "prod"));
        assertEquals(Map.of("keep", "me", "env", "prod"), service.listTagsForResource(local));
    }

    /** Stubs one local resource of every taggable type, each named "res" and tagged keep=me. */
    private void stubLocalTaggableResources() {
        Map<String, String> current = new LinkedHashMap<>(Map.of("keep", "me"));
        Cluster cluster = new Cluster();
        Snapshot snapshot = new Snapshot();
        ClusterParameterGroup parameterGroup = new ClusterParameterGroup();
        ClusterSubnetGroup subnetGroup = new ClusterSubnetGroup();
        SnapshotCopyGrant grant = new SnapshotCopyGrant("res", "key");
        SnapshotSchedule schedule = new SnapshotSchedule();
        cluster.setTags(current);
        snapshot.setTags(current);
        parameterGroup.setTags(current);
        subnetGroup.setTags(current);
        grant.setTags(current);
        schedule.setTags(current);
        when(clusterBackend.get("res")).thenReturn(Optional.of(cluster));
        when(snapshotBackend.get("res")).thenReturn(Optional.of(snapshot));
        when(parameterGroupBackend.get(regionalKey("res"))).thenReturn(Optional.of(parameterGroup));
        when(subnetGroupBackend.get(regionalKey("res"))).thenReturn(Optional.of(subnetGroup));
        when(snapshotCopyGrantBackend.get(regionalKey("res"))).thenReturn(Optional.of(grant));
        when(snapshotScheduleBackend.get(regionalKey("res"))).thenReturn(Optional.of(schedule));
    }

    @Test
    void snapshotScheduleRejectsOutOfRangeCronFields() {
        when(snapshotScheduleBackend.get(regionalKey("invalid-cron"))).thenReturn(Optional.empty());

        AwsException failure = assertThrows(AwsException.class, () -> service.createSnapshotSchedule(
                "invalid-cron", null, List.of("cron(60 12 *)"), Map.of()));

        assertEquals("InvalidSchedule", failure.getErrorCode());
    }

    private static String extractResourceId(String arn) {
        String resource = arn.substring(arn.lastIndexOf(':') + 1);
        return resource.contains("/") ? resource.substring(resource.lastIndexOf('/') + 1) : resource;
    }

    // ── passwordValidatorFor / GetClusterCredentials broker wiring ─────────────

    private void seedCluster(String accountId, String clusterId) {
        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier(clusterId);
        cluster.setMasterUsername("admin");
        cluster.setMasterPassword("SecretPass1");
        when(clusterBackend.getForAccount(accountId, clusterId)).thenReturn(Optional.of(cluster));
    }

    @Test
    void passwordValidatorAcceptsMasterPair() {
        seedCluster("acc", "c1");

        PasswordValidator validator =
                service.passwordValidatorForTesting("acc", "c1");

        assertEquals(PasswordValidator.AuthResult.MASTER_EQUIVALENT,
                validator.validate("admin", "SecretPass1"));
    }

    @Test
    void passwordValidatorRejectsEverythingWhenClusterRowIsAbsent() {
        when(clusterBackend.getForAccount("acc", "gone")).thenReturn(Optional.empty());

        PasswordValidator validator = service.passwordValidatorForTesting("acc", "gone");

        assertEquals(PasswordValidator.AuthResult.REJECT, validator.validate("admin", "SecretPass1"));
        assertEquals(PasswordValidator.AuthResult.REJECT, validator.validate("analyst", "anything"));
    }

    @Test
    void passwordValidatorRejectsMasterUserWithWrongPassword() {
        seedCluster("acc", "c1");

        PasswordValidator validator = service.passwordValidatorForTesting("acc", "c1");

        assertEquals(PasswordValidator.AuthResult.REJECT,
                validator.validate("admin", "not-the-master-password"));
    }

    @Test
    void passwordValidatorAcceptsLiveBrokerCredentialAsMasterEquivalent() {
        seedCluster("acc", "c1");
        TempCredential cred = credentialBroker.issue("acc", "c1", "analyst", List.of(), 900);
        PasswordValidator validator =
                service.passwordValidatorForTesting("acc", "c1");

        assertEquals(PasswordValidator.AuthResult.MASTER_EQUIVALENT,
                validator.validate("analyst", cred.password()));
    }

    @Test
    void passwordValidatorRejectsKnownBrokerUserWithWrongPassword() {
        seedCluster("acc", "c1");
        credentialBroker.issue("acc", "c1", "analyst", List.of(), 900);
        PasswordValidator validator =
                service.passwordValidatorForTesting("acc", "c1");

        assertEquals(PasswordValidator.AuthResult.REJECT,
                validator.validate("analyst", "nope"));
    }

    @Test
    void passwordValidatorPassesThroughUnknownUser() {
        seedCluster("acc", "c1");
        PasswordValidator validator =
                service.passwordValidatorForTesting("acc", "c1");

        assertEquals(PasswordValidator.AuthResult.PASSTHROUGH,
                validator.validate("someone-else", "whatever"));
    }

    @Test
    void reservedProxyPortsAreSharedBetweenAllCallersAndReusableOnceReleased() {
        int first = service.reserveProxyPort();
        int second = service.reserveProxyPort();

        assertEquals(7100, first);
        assertEquals(7101, second);
        assertFalse(service.reserveProxyPort(first), "a port already handed out cannot be reserved again");
        assertTrue(service.reserveProxyPort(7150), "a specific free port, such as a persisted one, can be reserved");
        assertEquals(7102, service.reserveProxyPort(), "reserving a specific port does not disturb the sequence");

        service.releaseProxyPort(first);
        assertTrue(service.reserveProxyPort(first));
        assertFalse(service.reserveProxyPort(0), "port 0 is never a real port");
    }

    @Test
    void advertisedEndpointUsesTheConfiguredHostAndTheGivenPort() {
        Endpoint endpoint = service.advertisedEndpoint(7123);

        assertEquals("localhost", endpoint.getAddress());
        assertEquals(7123, endpoint.getPort());
    }
}
