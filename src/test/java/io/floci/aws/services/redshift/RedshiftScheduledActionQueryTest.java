package io.floci.aws.services.redshift;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.redshift.model.ScheduledAction;
import io.floci.core.storage.InMemoryStorage;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.core.type.TypeReference;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RedshiftScheduledActionQueryTest {
    private static final String ACCOUNT_ID = "123456789012";
    private static final String ROLE_ARN = "arn:aws:iam::" + ACCOUNT_ID + ":role/scheduler";

    private RedshiftQueryHandler handler;

    @BeforeEach
    @SuppressWarnings({"unchecked", "rawtypes"})
    void setUp() {
        AccountAwareStorageBackend<ScheduledAction> store =
                new AccountAwareStorageBackend<>(new InMemoryStorage<String, ScheduledAction>(), null, ACCOUNT_ID);
        StorageFactory storageFactory = mock(StorageFactory.class);
        when(storageFactory.create(eq("redshift"), eq("redshift-scheduled-actions.json"),
                any(TypeReference.class))).thenReturn((AccountAwareStorageBackend) store);
        RedshiftService redshift = mock(RedshiftService.class);
        when(redshift.clusterExists(anyString(), anyString())).thenReturn(true);
        RegionResolver regionResolver = mock(RegionResolver.class);
        when(regionResolver.getAccountId()).thenReturn(ACCOUNT_ID);
        RedshiftScheduledActionService scheduledActions = new RedshiftScheduledActionService(
                storageFactory, redshift, mock(RedshiftScheduledActionAuthorizer.class), regionResolver,
                Clock.fixed(Instant.parse("2026-11-20T12:15:00Z"), ZoneOffset.UTC));
        handler = new RedshiftQueryHandlerBuilder().service(redshift).regionResolver(regionResolver)
                .scheduledActions(scheduledActions).build();
    }

    private static MultivaluedMap<String, String> createParams(String name) {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.add("ScheduledActionName", name);
        params.add("IamRole", ROLE_ARN);
        params.add("Schedule", "cron(0 22 * * ? *)");
        params.add("TargetAction.PauseCluster.ClusterIdentifier", "analytics");
        params.add("ScheduledActionDescription", "pause at night");
        return params;
    }

    private static String body(Response response) {
        return String.valueOf(response.getEntity());
    }

    @Test
    void createReturnsTheActionWithItsStateAndNextInvocations() {
        String xml = body(handler.handle("CreateScheduledAction", createParams("nightly")));

        assertTrue(xml.contains("<ScheduledActionName>nightly</ScheduledActionName>"), xml);
        assertTrue(xml.contains("<TargetAction><PauseCluster><ClusterIdentifier>analytics</ClusterIdentifier>"
                + "</PauseCluster></TargetAction>"), xml);
        assertTrue(xml.contains("<State>ACTIVE</State>"), xml);
        assertTrue(xml.contains("<ScheduledActionTime>2026-11-20T22:00:00Z</ScheduledActionTime>"), xml);
        assertTrue(xml.contains("<ScheduledActionDescription>pause at night</ScheduledActionDescription>"), xml);
    }

    @Test
    void describeListsTheActionsFilteredByClusterAndModifyDisablesOne() {
        handler.handle("CreateScheduledAction", createParams("nightly"));
        MultivaluedMap<String, String> modify = new MultivaluedHashMap<>();
        modify.add("ScheduledActionName", "nightly");
        modify.add("Enable", "false");

        assertTrue(body(handler.handle("ModifyScheduledAction", modify)).contains("<State>DISABLED</State>"));

        MultivaluedMap<String, String> describe = new MultivaluedHashMap<>();
        describe.add("Filters.ScheduledActionFilter.1.Name", "cluster-identifier");
        describe.add("Filters.ScheduledActionFilter.1.Values.item.1", "analytics");
        String xml = body(handler.handle("DescribeScheduledActions", describe));
        assertTrue(xml.contains("<ScheduledActions><ScheduledAction><ScheduledActionName>nightly"), xml);

        describe.putSingle("Filters.ScheduledActionFilter.1.Values.item.1", "other");
        assertTrue(body(handler.handle("DescribeScheduledActions", describe))
                .contains("<ScheduledActions></ScheduledActions>"));
    }

    @Test
    void activeFlagKeepsEnabledOrDisabledActionsAndAbsentMeansAll() {
        handler.handle("CreateScheduledAction", createParams("on"));
        handler.handle("CreateScheduledAction", createParams("off"));
        MultivaluedMap<String, String> disable = new MultivaluedHashMap<>();
        disable.add("ScheduledActionName", "off");
        disable.add("Enable", "false");
        handler.handle("ModifyScheduledAction", disable);

        MultivaluedMap<String, String> describe = new MultivaluedHashMap<>();
        String all = body(handler.handle("DescribeScheduledActions", describe));
        assertTrue(all.contains("<ScheduledActionName>on<") && all.contains("<ScheduledActionName>off<"), all);

        describe.putSingle("Active", "false");
        String disabled = body(handler.handle("DescribeScheduledActions", describe));
        assertTrue(disabled.contains("<ScheduledActionName>off<") && !disabled.contains("<ScheduledActionName>on<"),
                disabled);

        describe.putSingle("Active", "true");
        String enabled = body(handler.handle("DescribeScheduledActions", describe));
        assertTrue(enabled.contains("<ScheduledActionName>on<") && !enabled.contains("<ScheduledActionName>off<"),
                enabled);
    }

    @Test
    void aNonBooleanEnableOrActiveIsRefusedAndNeverChangesState() {
        MultivaluedMap<String, String> create = createParams("typo");
        create.add("Enable", "maybe");
        assertEquals("InvalidParameterValue", assertThrows(AwsException.class,
                () -> handler.handle("CreateScheduledAction", create)).getErrorCode());

        handler.handle("CreateScheduledAction", createParams("nightly"));
        MultivaluedMap<String, String> modify = new MultivaluedHashMap<>();
        modify.add("ScheduledActionName", "nightly");
        modify.add("Enable", "maybe");
        assertEquals("InvalidParameterValue", assertThrows(AwsException.class,
                () -> handler.handle("ModifyScheduledAction", modify)).getErrorCode());

        MultivaluedMap<String, String> describe = new MultivaluedHashMap<>();
        describe.add("Active", "maybe");
        assertEquals("InvalidParameterValue", assertThrows(AwsException.class,
                () -> handler.handle("DescribeScheduledActions", describe)).getErrorCode());

        describe.remove("Active");
        assertTrue(body(handler.handle("DescribeScheduledActions", describe)).contains("<State>ACTIVE</State>"));
    }

    @Test
    void deleteRemovesTheActionAndAMissingOneIsNotFound() {
        handler.handle("CreateScheduledAction", createParams("nightly"));
        MultivaluedMap<String, String> delete = new MultivaluedHashMap<>();
        delete.add("ScheduledActionName", "nightly");

        assertEquals(200, handler.handle("DeleteScheduledAction", delete).getStatus());
        AwsException failure = assertThrows(AwsException.class,
                () -> handler.handle("DeleteScheduledAction", delete));
        assertEquals("ScheduledActionNotFound", failure.getErrorCode());
    }

    @Test
    void resizeTargetParsesRendersModifiesAndFiltersEveryResizeClusterMember() {
        MultivaluedMap<String, String> resize = createParams("resize");
        resize.remove("TargetAction.PauseCluster.ClusterIdentifier");
        resize.add("TargetAction.ResizeCluster.ClusterIdentifier", "analytics");
        resize.add("TargetAction.ResizeCluster.ClusterType", "multi-node");
        resize.add("TargetAction.ResizeCluster.NodeType", "ra3.xlplus");
        resize.add("TargetAction.ResizeCluster.NumberOfNodes", "4");
        resize.add("TargetAction.ResizeCluster.Classic", "false");
        resize.add("TargetAction.ResizeCluster.ReservedNodeId", "res-1");
        resize.add("TargetAction.ResizeCluster.TargetReservedNodeOfferingId", "off-1");

        String created = body(handler.handle("CreateScheduledAction", resize));
        assertTrue(created.contains("<ResizeCluster>"), created);
        assertTrue(created.contains("<ClusterIdentifier>analytics</ClusterIdentifier>"), created);
        assertTrue(created.contains("<ClusterType>multi-node</ClusterType>"), created);
        assertTrue(created.contains("<NodeType>ra3.xlplus</NodeType>"), created);
        assertTrue(created.contains("<NumberOfNodes>4</NumberOfNodes>"), created);
        assertTrue(created.contains("<Classic>false</Classic>"), created);
        assertTrue(created.contains("<ReservedNodeId>res-1</ReservedNodeId>"), created);
        assertTrue(created.contains("<TargetReservedNodeOfferingId>off-1</TargetReservedNodeOfferingId>"), created);

        MultivaluedMap<String, String> modify = new MultivaluedHashMap<>();
        modify.add("ScheduledActionName", "resize");
        modify.add("TargetAction.ResizeCluster.ClusterIdentifier", "analytics");
        modify.add("TargetAction.ResizeCluster.ClusterType", "single-node");
        modify.add("TargetAction.ResizeCluster.NodeType", "ra3.large");
        modify.add("TargetAction.ResizeCluster.NumberOfNodes", "1");
        modify.add("TargetAction.ResizeCluster.Classic", "true");
        String modified = body(handler.handle("ModifyScheduledAction", modify));
        assertTrue(modified.contains("<ClusterType>single-node</ClusterType>"), modified);
        assertTrue(modified.contains("<NodeType>ra3.large</NodeType>"), modified);
        assertTrue(modified.contains("<NumberOfNodes>1</NumberOfNodes>"), modified);
        assertTrue(modified.contains("<Classic>true</Classic>"), modified);
        assertFalse(modified.contains("<ReservedNodeId>"), modified);
        assertFalse(modified.contains("<TargetReservedNodeOfferingId>"), modified);

        MultivaluedMap<String, String> describe = new MultivaluedHashMap<>();
        describe.add("TargetActionType", "ResizeCluster");
        String described = body(handler.handle("DescribeScheduledActions", describe));
        assertTrue(described.contains("<ScheduledActionName>resize</ScheduledActionName>"), described);
        assertTrue(described.contains("<NodeType>ra3.large</NodeType>"), described);

        MultivaluedMap<String, String> switchToPause = new MultivaluedHashMap<>();
        switchToPause.add("ScheduledActionName", "resize");
        switchToPause.add("TargetAction.PauseCluster.ClusterIdentifier", "analytics");
        String switched = body(handler.handle("ModifyScheduledAction", switchToPause));
        assertTrue(switched.contains("<PauseCluster>"), switched);
        assertFalse(switched.contains("<ResizeCluster>"), switched);
        assertFalse(switched.contains("<NodeType>"), switched);

        MultivaluedMap<String, String> blankOptional = createParams("blank-opt");
        blankOptional.remove("TargetAction.PauseCluster.ClusterIdentifier");
        blankOptional.add("TargetAction.ResizeCluster.ClusterIdentifier", "analytics");
        blankOptional.add("TargetAction.ResizeCluster.ClusterType", "   ");
        blankOptional.add("TargetAction.ResizeCluster.NodeType", "ra3.xlplus");
        String createdBlankOpt = body(handler.handle("CreateScheduledAction", blankOptional));
        assertTrue(createdBlankOpt.contains("<NodeType>ra3.xlplus</NodeType>"), createdBlankOpt);
        assertFalse(createdBlankOpt.contains("<ClusterType>"), createdBlankOpt);

        MultivaluedMap<String, String> missingCluster = createParams("missing-cluster");
        missingCluster.remove("TargetAction.PauseCluster.ClusterIdentifier");
        missingCluster.add("TargetAction.ResizeCluster.NodeType", "ra3.xlplus");
        assertEquals("InvalidParameterValue", assertThrows(AwsException.class,
                () -> handler.handle("CreateScheduledAction", missingCluster)).getErrorCode());

        MultivaluedMap<String, String> badNodes = createParams("bad-nodes");
        badNodes.remove("TargetAction.PauseCluster.ClusterIdentifier");
        badNodes.add("TargetAction.ResizeCluster.ClusterIdentifier", "analytics");
        badNodes.add("TargetAction.ResizeCluster.NumberOfNodes", "two");
        assertEquals("InvalidParameterValue", assertThrows(AwsException.class,
                () -> handler.handle("CreateScheduledAction", badNodes)).getErrorCode());

        MultivaluedMap<String, String> badClassic = createParams("bad-classic");
        badClassic.remove("TargetAction.PauseCluster.ClusterIdentifier");
        badClassic.add("TargetAction.ResizeCluster.ClusterIdentifier", "analytics");
        badClassic.add("TargetAction.ResizeCluster.Classic", "maybe");
        assertEquals("InvalidParameterValue", assertThrows(AwsException.class,
                () -> handler.handle("CreateScheduledAction", badClassic)).getErrorCode());
    }

    @Test
    void ambiguousTargetsAreRefused() {
        MultivaluedMap<String, String> both = createParams("both");
        both.add("TargetAction.ResumeCluster.ClusterIdentifier", "analytics");
        assertEquals("InvalidScheduledAction", assertThrows(AwsException.class,
                () -> handler.handle("CreateScheduledAction", both)).getErrorCode());
    }
}
