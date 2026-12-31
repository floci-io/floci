package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.mwaa.MwaaService;
import io.floci.aws.services.mwaa.model.CreateEnvironmentRequest;
import io.floci.aws.services.mwaa.model.Environment;
import io.floci.aws.services.mwaa.model.EnvironmentStatus;
import io.floci.aws.services.mwaa.model.IdentityCenterConfiguration;
import io.floci.aws.services.mwaa.model.LoggingConfiguration;
import io.floci.aws.services.mwaa.model.ModuleLoggingConfiguration;
import io.floci.aws.services.mwaa.model.NetworkConfiguration;
import io.floci.aws.services.mwaa.model.TeamConfig;
import io.floci.aws.services.mwaa.model.UpdateEnvironmentRequest;
import io.floci.aws.services.mwaa.model.UpdateTeamsInput;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** {@code AWS::MWAA::Environment} in isolation, with the MWAA service mocked. */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class MwaaCfnProvisionerTest {

    private static final String TYPE = "AWS::MWAA::Environment";
    private static final String REGION = "us-east-1";
    private static final String ARN = "arn:aws:airflow:us-east-1:000000000000:environment/etl";
    private static final String TEMPLATE = """
            {"Name": "etl", "DagS3Path": "dags", "SourceBucketArn": "arn:aws:s3:::airflow-dags",
             "ExecutionRoleArn": "arn:aws:iam::000000000000:role/airflow",
             "NetworkConfiguration": {"SubnetIds": ["subnet-1", "subnet-2"], "SecurityGroupIds": ["sg-1"]},
             "AirflowConfigurationOptions": {"core.parallelism": 16, "core.load_examples": false},
             "MaxWorkers": "5", "Tags": {"team": "data", "cost": 7}}
            """;
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final MwaaService mwaa = mock(MwaaService.class);
    private final MwaaCfnProvisioner provisioner = new MwaaCfnProvisioner(mwaa);

    private static ProvisionContext ctx(String priorPhysicalId, JsonNode priorProperties) {
        return new ProvisionContext(CloudFormationTemplateEngine.standalone("000000000000", REGION, "my-stack",
                MAPPER, null), REGION, "000000000000", "my-stack", priorPhysicalId, event -> { }, priorProperties);
    }

    private static StackResource resource() {
        StackResource r = new StackResource();
        r.setLogicalId("Airflow");
        r.setResourceType(TYPE);
        r.setAttributes(new HashMap<>());
        return r;
    }

    /** The resource as the create that made environment {@code etl} left it. */
    private static StackResource provisioned() {
        StackResource r = resource();
        r.setPhysicalId("etl");
        r.getAttributes().put("Arn", ARN);
        r.getAttributes().put(MwaaCfnProvisioner.MANAGED_TAGS_ATTR, "[\"team\",\"cost\"]");
        return r;
    }

    private static Environment environment(EnvironmentStatus status) {
        Environment environment = new Environment();
        environment.setName("etl");
        environment.setArn(ARN);
        environment.setStatus(status);
        environment.setDagS3Path("dags");
        environment.setAirflowVersion("2.10.3");
        environment.setMaxWorkers(5);
        environment.setWebserverUrl("localhost:8081");
        environment.setDbPassword("db-secret");
        NetworkConfiguration network = new NetworkConfiguration();
        network.setSubnetIds(List.of("subnet-1", "subnet-2"));
        network.setSecurityGroupIds(List.of("sg-1"));
        environment.setNetworkConfiguration(network);
        environment.setAirflowConfigurationOptions(Map.of("core.parallelism", "16", "core.load_examples", "false"));
        environment.setTags(new HashMap<>(Map.of("team", "data", "cost", "7", "outside", "kept")));
        return environment;
    }

    private static AwsException notFound() {
        return new AwsException("ResourceNotFoundException", "No environment found for name: etl", 404);
    }

    private static ObjectNode template() {
        return (ObjectNode) json(TEMPLATE);
    }

    private static JsonNode json(String text) {
        try {
            return MAPPER.readTree(text);
        } catch (JacksonException e) {
            throw new IllegalArgumentException(text, e);
        }
    }

    private UpdateEnvironmentRequest updateSent() {
        ArgumentCaptor<UpdateEnvironmentRequest> sent = ArgumentCaptor.forClass(UpdateEnvironmentRequest.class);
        verify(mwaa).updateEnvironment(eq("etl"), sent.capture());
        return sent.getValue();
    }

    @Test
    void aCreateWaitsUntilTheEnvironmentIsAvailable() {
        Environment creating = environment(EnvironmentStatus.CREATING);
        creating.setWebserverUrl(null);
        when(mwaa.getEnvironment("etl")).thenThrow(notFound()).thenReturn(creating)
                .thenReturn(environment(EnvironmentStatus.AVAILABLE));
        when(mwaa.createEnvironment(eq("etl"), any())).thenReturn(creating);
        StackResource r = resource();

        provisioner.provision(r, template(), ctx(null, null));

        ArgumentCaptor<CreateEnvironmentRequest> sent = ArgumentCaptor.forClass(CreateEnvironmentRequest.class);
        verify(mwaa).createEnvironment(eq("etl"), sent.capture());
        assertEquals(5, sent.getValue().getMaxWorkers());
        assertEquals(Map.of("core.parallelism", "16", "core.load_examples", "false"),
                sent.getValue().getAirflowConfigurationOptions());
        assertEquals(Map.of("team", "data", "cost", "7"), sent.getValue().getTags());
        assertEquals(List.of("subnet-1", "subnet-2"), sent.getValue().getNetworkConfiguration().getSubnetIds());
        assertEquals("etl", r.getPhysicalId());
        assertEquals(ARN, r.getAttributes().get("Arn"));
        assertEquals("localhost:8081", r.getAttributes().get("WebserverUrl"));
        verify(mwaa, times(3)).getEnvironment("etl");
    }

    /** As AWS's handler does, so the endpoints the environment waits for can be in the same template. */
    @Test
    void aCreateIsThroughOnceTheEnvironmentWaitsForItsEndpoints() {
        Environment pending = environment(EnvironmentStatus.PENDING);
        pending.setDatabaseVpcEndpointService("com.amazonaws.vpce.us-east-1.vpce-svc-1");
        when(mwaa.getEnvironment("etl")).thenThrow(notFound()).thenReturn(pending);
        when(mwaa.createEnvironment(eq("etl"), any())).thenReturn(pending);
        StackResource r = resource();
        ObjectNode template = template();
        template.put("EndpointManagement", "CUSTOMER");

        provisioner.provision(r, template, ctx(null, null));

        ArgumentCaptor<CreateEnvironmentRequest> sent = ArgumentCaptor.forClass(CreateEnvironmentRequest.class);
        verify(mwaa).createEnvironment(eq("etl"), sent.capture());
        assertEquals("CUSTOMER", sent.getValue().getEndpointManagement());
        assertEquals("com.amazonaws.vpce.us-east-1.vpce-svc-1", r.getAttributes().get("DatabaseVpcEndpointService"));
        assertFalse(r.getAttributes().containsKey("WebserverVpcEndpointService"));
        assertEquals("localhost:8081", r.getAttributes().get("WebserverUrl"));
    }

    @Test
    void anUpdateOfAnEnvironmentThatWaitsForItsEndpointsIsThrough() {
        when(mwaa.getEnvironment("etl")).thenReturn(environment(EnvironmentStatus.PENDING));
        StackResource r = provisioned();

        provisioner.provision(r, template(), ctx("etl", template()));

        verify(mwaa).updateEnvironment(eq("etl"), any());
        assertEquals("etl", r.getPhysicalId());
    }

    /** A replacement starts from the attributes of the environment it replaces. */
    @Test
    void anEnvironmentWithoutEndpointServicesKeepsNoneOfAnEarlierOne() {
        when(mwaa.getEnvironment("etl")).thenThrow(notFound()).thenReturn(environment(EnvironmentStatus.AVAILABLE));
        when(mwaa.createEnvironment(eq("etl"), any())).thenReturn(environment(EnvironmentStatus.CREATING));
        StackResource r = resource();
        r.getAttributes().put("DatabaseVpcEndpointService", "com.amazonaws.vpce.us-east-1.vpce-svc-1");
        r.getAttributes().put("WebserverVpcEndpointService", "com.amazonaws.vpce.us-east-1.vpce-svc-2");

        provisioner.provision(r, template(), ctx(null, null));

        assertFalse(r.getAttributes().containsKey("DatabaseVpcEndpointService"));
        assertFalse(r.getAttributes().containsKey("WebserverVpcEndpointService"));
    }

    @Test
    void aCreateThatFailsRemovesTheEnvironment() {
        when(mwaa.getEnvironment("etl")).thenThrow(notFound())
                .thenReturn(environment(EnvironmentStatus.CREATE_FAILED)).thenThrow(notFound());
        when(mwaa.createEnvironment(eq("etl"), any())).thenReturn(environment(EnvironmentStatus.CREATING));

        AwsException failure = assertThrows(AwsException.class,
                () -> provisioner.provision(resource(), template(), ctx(null, null)));

        assertEquals("NotStabilized", failure.getErrorCode());
        assertEquals("Creation failed", failure.getMessage());
        verify(mwaa).deleteEnvironment("etl");
    }

    @Test
    void aTakenNameIsRefusedAndItsEnvironmentKept() {
        when(mwaa.getEnvironment("etl")).thenReturn(environment(EnvironmentStatus.AVAILABLE));

        AwsException failure = assertThrows(AwsException.class,
                () -> provisioner.provision(resource(), template(), ctx(null, null)));

        assertEquals("AlreadyExists", failure.getErrorCode());
        verify(mwaa, never()).createEnvironment(any(), any());
        verify(mwaa, never()).deleteEnvironment(any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"Arn", "WebserverUrl", "CeleryExecutorQueue"})
    void aReadOnlyPropertyIsRefused(String property) {
        assertThrows(AwsException.class, () -> provisioner.provision(resource(),
                template().put(property, "x"), ctx(null, null)));
        verifyNoInteractions(mwaa);
    }

    @Test
    void theApisConstraintsHoldForATemplate() {
        when(mwaa.getEnvironment("etl")).thenThrow(notFound());

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(resource(),
                template().put("WebserverAccessMode", "EVERYONE"), ctx(null, null)));

        assertEquals("ValidationException", failure.getErrorCode());
        verify(mwaa, never()).createEnvironment(any(), any());
    }

    @Test
    void anUpdateSendsTheTemplateAndKeepsTagsSetOutsideTheStack() {
        when(mwaa.getEnvironment("etl")).thenReturn(environment(EnvironmentStatus.AVAILABLE));
        ObjectNode changed = template().put("MaxWorkers", 8);
        changed.putObject("Tags").put("team", "ml");
        StackResource r = provisioned();

        provisioner.provision(r, changed, ctx("etl", template()));

        UpdateEnvironmentRequest sent = updateSent();
        assertEquals(8, sent.getMaxWorkers());
        assertEquals("dags", sent.getDagS3Path());
        assertEquals(Map.of("core.load_examples", "false", "core.parallelism", "16"),
                sent.getAirflowConfigurationOptions());
        verify(mwaa).untagResource(REGION, ARN, List.of("cost"));
        verify(mwaa).tagResource(REGION, ARN, Map.of("team", "ml"));
        assertEquals("[\"team\"]", r.getAttributes().get(MwaaCfnProvisioner.MANAGED_TAGS_ATTR));
        verify(mwaa, never()).createEnvironment(any(), any());
    }

    @Test
    void changedOptionsReachUpdateEnvironment() {
        when(mwaa.getEnvironment("etl")).thenReturn(environment(EnvironmentStatus.AVAILABLE));
        ObjectNode changed = template();
        changed.putObject("AirflowConfigurationOptions").put("core.parallelism", 32);

        provisioner.provision(provisioned(), changed, ctx("etl", template()));

        assertEquals(Map.of("core.parallelism", "32"), updateSent().getAirflowConfigurationOptions());
    }

    @Test
    void identityCenterReachesUpdateEnvironment() {
        when(mwaa.getEnvironment("etl")).thenReturn(environment(EnvironmentStatus.AVAILABLE));
        ObjectNode changed = template();
        changed.putObject("IdentityCenterConfiguration").put("StartUrl", "https://example.awsapps.com/start")
                .put("IdentityStoreId", "d-1234567890");

        provisioner.provision(provisioned(), changed, ctx("etl", template()));

        assertEquals(new IdentityCenterConfiguration("https://example.awsapps.com/start", "d-1234567890"),
                updateSent().getIdentityCenterConfiguration());
    }

    @Test
    void theTemplatesTeamsReachUpdateEnvironmentAsAChange() {
        TeamConfig folder = new TeamConfig("arn:aws:s3:::teams", "analytics/");
        Environment live = environment(EnvironmentStatus.AVAILABLE);
        live.setTeams(Map.of("analytics", folder, "finance", folder));
        when(mwaa.getEnvironment("etl")).thenReturn(live);
        ObjectNode changed = template();
        changed.putObject("Teams").putObject("ml-ops").put("SourceBucketArn", "arn:aws:s3:::teams")
                .put("DagS3Path", "ml-ops/");
        changed.withObject("Teams").putObject("analytics").put("SourceBucketArn", folder.sourceBucketArn())
                .put("DagS3Path", folder.dagS3Path());

        provisioner.provision(provisioned(), changed, ctx("etl", template()));

        assertEquals(new UpdateTeamsInput(Map.of("analytics", folder, "ml-ops",
                new TeamConfig("arn:aws:s3:::teams", "ml-ops/")), List.of("finance")), updateSent().getTeams());
    }

    @Test
    void anEmptyMapOfTeamsRemovesThemAndNoneAtAllLeavesThem() {
        Environment live = environment(EnvironmentStatus.AVAILABLE);
        live.setTeams(Map.of("analytics", new TeamConfig("arn:aws:s3:::teams", "analytics/")));
        when(mwaa.getEnvironment("etl")).thenReturn(live);
        ObjectNode withoutTeams = template();
        withoutTeams.putObject("Teams");

        provisioner.provision(provisioned(), withoutTeams, ctx("etl", template()));
        provisioner.provision(provisioned(), template().put("MaxWorkers", 8), ctx("etl", template()));

        ArgumentCaptor<UpdateEnvironmentRequest> sent = ArgumentCaptor.forClass(UpdateEnvironmentRequest.class);
        verify(mwaa, times(2)).updateEnvironment(eq("etl"), sent.capture());
        assertEquals(new UpdateTeamsInput(null, List.of("analytics")), sent.getAllValues().getFirst().getTeams());
        assertNull(sent.getValue().getTeams());
    }

    @Test
    void anUpdateThatFailsTakesTheFirstTeamsItAddedOffAgain() {
        TeamConfig folder = new TeamConfig("arn:aws:s3:::teams", "ml-ops/");
        Environment after = environment(EnvironmentStatus.UPDATE_FAILED);
        after.setTeams(Map.of("ml-ops", folder));
        when(mwaa.getEnvironment("etl")).thenReturn(environment(EnvironmentStatus.AVAILABLE), after, after,
                environment(EnvironmentStatus.AVAILABLE));
        ObjectNode changed = template();
        changed.putObject("Teams").putObject("ml-ops").put("SourceBucketArn", folder.sourceBucketArn())
                .put("DagS3Path", folder.dagS3Path());

        assertThrows(AwsException.class, () -> provisioner.provision(provisioned(), changed, ctx("etl", template())));

        ArgumentCaptor<UpdateEnvironmentRequest> sent = ArgumentCaptor.forClass(UpdateEnvironmentRequest.class);
        verify(mwaa, times(2)).updateEnvironment(eq("etl"), sent.capture());
        assertEquals(new UpdateTeamsInput(null, List.of("ml-ops")), sent.getValue().getTeams());
    }

    @Test
    void anUpdateThatFailsPutsItsTeamsBack() {
        TeamConfig folder = new TeamConfig("arn:aws:s3:::teams", "analytics/");
        Environment before = environment(EnvironmentStatus.AVAILABLE);
        before.setTeams(Map.of("analytics", folder));
        Environment after = environment(EnvironmentStatus.UPDATE_FAILED);
        after.setTeams(Map.of("ml-ops", folder));
        Environment restored = environment(EnvironmentStatus.AVAILABLE);
        restored.setTeams(before.getTeams());
        when(mwaa.getEnvironment("etl")).thenReturn(before, after, after, restored);
        ObjectNode changed = template();
        changed.putObject("Teams").putObject("ml-ops").put("SourceBucketArn", folder.sourceBucketArn())
                .put("DagS3Path", folder.dagS3Path());

        assertThrows(AwsException.class, () -> provisioner.provision(provisioned(), changed, ctx("etl", template())));

        ArgumentCaptor<UpdateEnvironmentRequest> sent = ArgumentCaptor.forClass(UpdateEnvironmentRequest.class);
        verify(mwaa, times(2)).updateEnvironment(eq("etl"), sent.capture());
        assertEquals(new UpdateTeamsInput(Map.of("analytics", folder), List.of("ml-ops")),
                sent.getValue().getTeams());
    }

    @Test
    void anUpdateThatFailsPutsTheSettingsBack() {
        Environment live = environment(EnvironmentStatus.AVAILABLE);
        when(mwaa.getEnvironment("etl")).thenReturn(live)
                .thenReturn(environment(EnvironmentStatus.UPDATE_FAILED))
                .thenReturn(environment(EnvironmentStatus.AVAILABLE));
        ObjectNode changed = template().put("MaxWorkers", 8);
        changed.putObject("Tags").put("stage", "new");
        StackResource r = provisioned();

        AwsException failure = assertThrows(AwsException.class,
                () -> provisioner.provision(r, changed, ctx("etl", template())));

        assertEquals("Update failed.", failure.getMessage());
        ArgumentCaptor<UpdateEnvironmentRequest> sent = ArgumentCaptor.forClass(UpdateEnvironmentRequest.class);
        verify(mwaa, times(2)).updateEnvironment(eq("etl"), sent.capture());
        assertEquals(5, sent.getAllValues().getLast().getMaxWorkers());
        verify(mwaa).untagResource(REGION, ARN, List.of("stage"));
        verify(mwaa).tagResource(REGION, ARN, Map.of("team", "data", "cost", "7"));
        assertFalse(r.getAttributes().containsKey(MwaaCfnProvisioner.SNAPSHOT_ATTR));
    }

    @Test
    void aFailureWhileTheEnvironmentIsUpdatingIsUndoneOnceTheUpdateIsOver() {
        when(mwaa.getEnvironment("etl")).thenReturn(environment(EnvironmentStatus.AVAILABLE));
        AtomicInteger busyLooks = new AtomicInteger();
        when(mwaa.updateEnvironment(eq("etl"), any())).thenAnswer(update -> {
            when(mwaa.getEnvironment("etl")).thenAnswer(look -> environment(busyLooks.incrementAndGet() < 3
                    ? EnvironmentStatus.UPDATING : EnvironmentStatus.AVAILABLE));
            return null;
        }).thenAnswer(restore -> {
            assertEquals(3, busyLooks.get(), "the restore came before the update was over");
            return null;
        });
        doThrow(new AwsException("ValidationException", "Too many tags", 400)).doNothing()
                .when(mwaa).tagResource(any(), any(), any());
        ObjectNode changed = template().put("AirflowVersion", "2.10.1");
        changed.putObject("Tags").put("stage", "new");
        StackResource r = provisioned();

        AwsException failure = assertThrows(AwsException.class,
                () -> provisioner.provision(r, changed, ctx("etl", template())));

        assertEquals("Too many tags", failure.getMessage());
        ArgumentCaptor<UpdateEnvironmentRequest> sent = ArgumentCaptor.forClass(UpdateEnvironmentRequest.class);
        verify(mwaa, times(2)).updateEnvironment(eq("etl"), sent.capture());
        assertEquals("2.10.3", sent.getAllValues().getLast().getAirflowVersion());
        assertFalse(r.getAttributes().containsKey(MwaaCfnProvisioner.SNAPSHOT_ATTR));
    }

    @Test
    void anEnvironmentStillUnavailableAfterTheRestoreKeepsTheSnapshot() {
        when(mwaa.getEnvironment("etl")).thenReturn(environment(EnvironmentStatus.AVAILABLE))
                .thenReturn(environment(EnvironmentStatus.UNAVAILABLE));
        StackResource r = provisioned();

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(r,
                template().put("MaxWorkers", 8), ctx("etl", template())));

        assertEquals("Update failed, Environment unavailable.", failure.getMessage());
        assertTrue(r.getAttributes().containsKey(MwaaCfnProvisioner.SNAPSHOT_ATTR));
        assertTrue(r.getAttributes().containsKey(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR));
        assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(r));
        assertTrue(r.getAttributes().containsKey(MwaaCfnProvisioner.SNAPSHOT_ATTR));
    }

    @Test
    void anUpdateWithATagOverTheLimitChangesNothing() {
        when(mwaa.getEnvironment("etl")).thenReturn(environment(EnvironmentStatus.AVAILABLE));
        ObjectNode changed = template().put("MaxWorkers", 8);
        changed.putObject("Tags").put("team", "x".repeat(257));

        AwsException failure = assertThrows(AwsException.class,
                () -> provisioner.provision(provisioned(), changed, ctx("etl", template())));

        assertEquals("ValidationException", failure.getErrorCode());
        verify(mwaa, never()).updateEnvironment(any(), any());
        verify(mwaa, never()).untagResource(any(), any(), any());
    }

    @Test
    void aTemplateWithoutSecurityGroupsCanStillUpdate() {
        when(mwaa.getEnvironment("etl")).thenReturn(environment(EnvironmentStatus.AVAILABLE));
        ObjectNode prior = template();
        ((ObjectNode) prior.get("NetworkConfiguration")).remove("SecurityGroupIds");

        provisioner.provision(provisioned(), prior.deepCopy().put("MaxWorkers", 8), ctx("etl", prior));

        UpdateEnvironmentRequest sent = updateSent();
        assertEquals(8, sent.getMaxWorkers());
        assertNull(sent.getNetworkConfiguration());
    }

    @Test
    void aLaterFailurePutsTheSettingsAndTagsBackOnce() {
        when(mwaa.getEnvironment("etl")).thenReturn(environment(EnvironmentStatus.AVAILABLE));
        ObjectNode changed = template().put("MaxWorkers", 8);
        changed.putObject("Tags").put("stage", "new");
        StackResource r = provisioned();
        provisioner.provision(r, changed, ctx("etl", template()));
        String snapshot = r.getAttributes().get(MwaaCfnProvisioner.SNAPSHOT_ATTR);
        assertFalse(snapshot.contains("db-secret"), snapshot);

        assertTrue(provisioner.rollbackUpdate(r));

        ArgumentCaptor<UpdateEnvironmentRequest> sent = ArgumentCaptor.forClass(UpdateEnvironmentRequest.class);
        verify(mwaa, times(2)).updateEnvironment(eq("etl"), sent.capture());
        assertEquals(5, sent.getAllValues().getLast().getMaxWorkers());
        assertEquals("16", sent.getAllValues().getLast().getAirflowConfigurationOptions().get("core.parallelism"));
        verify(mwaa).untagResource(REGION, ARN, List.of("stage"));
        verify(mwaa).tagResource(REGION, ARN, Map.of("team", "data", "cost", "7"));
        assertEquals("[\"team\",\"cost\"]", r.getAttributes().get(MwaaCfnProvisioner.MANAGED_TAGS_ATTR));
        assertFalse(provisioner.rollbackUpdate(r));
    }

    @Test
    void aRollbackBringsBackTheLogGroupAttributeOfALogTypeTheUpdateDisabled() {
        String attribute = "LoggingConfiguration.TaskLogs.CloudWatchLogGroupArn";
        String group = "arn:aws:logs:us-east-1:000000000000:log-group:airflow-etl-Task:*";
        ModuleLoggingConfiguration taskLogs = new ModuleLoggingConfiguration();
        taskLogs.setEnabled(true);
        taskLogs.setLogLevel("INFO");
        taskLogs.setCloudWatchLogGroupArn(group);
        Environment logging = environment(EnvironmentStatus.AVAILABLE);
        logging.setLoggingConfiguration(new LoggingConfiguration());
        logging.getLoggingConfiguration().setTaskLogs(taskLogs);
        when(mwaa.getEnvironment("etl")).thenReturn(logging);
        when(mwaa.updateEnvironment(eq("etl"), any())).thenAnswer(update -> {
            when(mwaa.getEnvironment("etl")).thenReturn(environment(EnvironmentStatus.AVAILABLE));
            return null;
        }).thenAnswer(restore -> {
            when(mwaa.getEnvironment("etl")).thenReturn(logging);
            return null;
        });
        StackResource r = provisioned();

        provisioner.provision(r, template().put("MaxWorkers", 8), ctx("etl", template()));
        assertFalse(r.getAttributes().containsKey(attribute));

        assertTrue(provisioner.rollbackUpdate(r));
        assertEquals(group, r.getAttributes().get(attribute));
    }

    @Test
    void anUpdateOfAnEnvironmentThatIsGoneFails() {
        when(mwaa.getEnvironment("etl")).thenThrow(notFound());

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(provisioned(),
                template().put("MaxWorkers", 8), ctx("etl", template())));

        assertEquals("NotFound", failure.getErrorCode());
    }

    @Test
    void otherSubnetsUnderTheSameNameAreRefused() {
        ObjectNode changed = template();
        ((ObjectNode) changed.get("NetworkConfiguration")).putArray("SubnetIds").add("subnet-3").add("subnet-4");

        AwsException failure = assertThrows(AwsException.class,
                () -> provisioner.provision(provisioned(), changed, ctx("etl", template())));

        assertTrue(failure.getMessage().contains("Rename etl"), failure.getMessage());
        verifyNoInteractions(mwaa);
    }

    @Test
    void otherSecurityGroupsAreAnUpdateInPlace() {
        when(mwaa.getEnvironment("etl")).thenReturn(environment(EnvironmentStatus.AVAILABLE));
        ObjectNode changed = template();
        ((ObjectNode) changed.get("NetworkConfiguration")).putArray("SecurityGroupIds").add("sg-2");

        provisioner.provision(provisioned(), changed, ctx("etl", template()));

        assertEquals(List.of("sg-2"), updateSent().getNetworkConfiguration().getSecurityGroupIds());
    }

    @Test
    void aDeleteWaitsUntilTheEnvironmentIsGone() {
        when(mwaa.getEnvironment("etl")).thenReturn(environment(EnvironmentStatus.DELETING)).thenThrow(notFound());

        provisioner.delete(TYPE, "etl", REGION);

        verify(mwaa).deleteEnvironment("etl");
        verify(mwaa, times(2)).getEnvironment("etl");
    }

    @Test
    void aDeleteOfAnEnvironmentThatIsGoneSucceedsAndAnyOtherFailurePropagates() {
        doThrow(notFound()).when(mwaa).deleteEnvironment("etl");
        provisioner.delete(TYPE, "etl", REGION);

        doThrow(new AwsException("InternalServerException", "no", 500)).when(mwaa).deleteEnvironment("etl");
        assertThrows(AwsException.class, () -> provisioner.delete(TYPE, "etl", REGION));
    }
}
