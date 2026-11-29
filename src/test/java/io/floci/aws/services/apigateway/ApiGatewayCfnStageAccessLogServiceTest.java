package io.floci.aws.services.apigateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.TlsCertificateManager;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.core.storage.StorageJson;
import io.floci.aws.services.apigateway.model.Stage;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.ApiGatewayRestApiCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContext;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

class ApiGatewayCfnStageAccessLogServiceTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String SNAPSHOT = "__FlociApiGatewayStageUpdateSnapshot";
    private static final String FORMAT = "\"AccessLogSetting\":{\"Format\":\"$context.requestId\"}";
    private static final String ARN = "arn:aws:logs:us-east-1:000000000000:log-group:stage-access";
    private final ObjectMapper mapper = new ObjectMapper();
    private final FailingStageStore store = new FailingStageStore();
    private final StackResource record = new StackResource();
    private ApiGatewayService api;
    private ApiGatewayRestApiCfnProvisioner provisioner;
    private String apiId;

    @BeforeEach
    void setUp() {
        api = new ApiGatewayService(new InMemoryStorageFactory(ACCOUNT).withStore("apigateway-stages.json", store),
                mock(EmulatorConfig.class), mock(TlsCertificateManager.class));
        provisioner = new ApiGatewayRestApiCfnProvisioner(api, null, mapper);
        apiId = api.createRestApi(REGION, Map.of("name", "logs-api")).getId();
        api.createStage(REGION, apiId, Map.of("stageName", "prod", "deploymentId", "dep"));
        record.setResourceType("AWS::ApiGateway::Stage");
        record.setPhysicalId("prod");
    }

    @Test
    void legacyTemplateDoesNotOwnLiveLogsOrResolveAnObsoleteValue() throws Exception {
        patch("destinationArn", ARN);
        patch("format", "$context.requestId $context.status");
        JsonNode obsolete = props("\"AccessLogSetting\":{\"Format\":\"{{resolve:ssm:gone}}\"}");
        provisioner.provision(record, props(""), new ProvisionContext(engine(UnaryOperator.identity()), REGION,
                ACCOUNT, "stage-test", "prod", event -> {}, obsolete, null, null,
                engine(value -> { throw new AssertionError("Prior value must not be resolved"); })));
        assertEquals(new Stage.AccessLogSettings(ARN, "$context.requestId $context.status"), stage().getAccessLogSettings());
    }

    @Test
    void rollbackPreservesSiblingWrittenAfterUpdateAndCanBeRetried() throws Exception {
        patch("format", "$context.requestId $context.status");
        update(FORMAT);
        assertEquals("$context.requestId", stage().getAccessLogSettings().format());
        patch("destinationArn", ARN);
        store.reject = true;
        assertThrows(IllegalStateException.class, () -> provisioner.rollbackUpdate(record));
        assertNotNull(record.getAttributes().get(SNAPSHOT));
        assertEquals(new Stage.AccessLogSettings(ARN, "$context.requestId"), stage().getAccessLogSettings());
        store.reject = false;
        assertTrue(provisioner.rollbackUpdate(record));
        assertEquals(new Stage.AccessLogSettings(ARN, "$context.requestId $context.status"), stage().getAccessLogSettings());
        assertFalse(provisioner.rollbackUpdate(record));
        update("");
        assertEquals("$context.requestId $context.status", stage().getAccessLogSettings().format());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void droppingLogsDoesNotClearARecreatedStage(boolean deleteFirst) throws Exception {
        update(FORMAT);
        if (deleteFirst) {
            api.deleteStage(REGION, apiId, "prod");
        }
        api.createStage(REGION, apiId, Map.of("stageName", "prod", "deploymentId", "external",
                "accessLogSettings", Map.of("format", "external $context.requestId", "destinationArn", ARN)));
        update("");
        assertEquals(new Stage.AccessLogSettings(ARN, "external $context.requestId"), stage().getAccessLogSettings());
        update(FORMAT);
        assertEquals(new Stage.AccessLogSettings(ARN, "$context.requestId"), stage().getAccessLogSettings());
        update("");
        assertEquals(new Stage.AccessLogSettings(ARN, null), stage().getAccessLogSettings());
    }

    @Test
    void undoSkipsStaleLogsButRetainsAddressBasedDeploymentRestore() throws Exception {
        patch("format", "old $context.requestId");
        update(FORMAT);
        api.deleteStage(REGION, apiId, "prod");
        api.createStage(REGION, apiId, Map.of("stageName", "prod", "deploymentId", "external",
                "accessLogSettings", Map.of("format", "external $context.requestId", "destinationArn", ARN)));
        assertTrue(provisioner.rollbackUpdate(record));
        assertEquals(new Stage.AccessLogSettings(ARN, "external $context.requestId"), stage().getAccessLogSettings());
        assertEquals("dep", stage().getDeploymentId());
        assertFalse(provisioner.rollbackUpdate(record));
    }

    @Test
    void legacyStoredStageAdoptsOnlyOnSuccessfulExplicitWriteAndKeepsIdentityAfterReload() throws Exception {
        String key = store.keys().iterator().next();
        store.put(key, StorageJson.mapper().readValue("""
                {"stageName":"prod","deploymentId":"dep","accessLogSettings":{"format":"external"}}
                """, Stage.class));
        update("");
        assertNull(stage().incarnation());
        store.reject = true;
        assertThrows(IllegalStateException.class, () -> update(FORMAT));
        assertNull(stage().incarnation());
        store.reject = false;
        update(FORMAT);
        String incarnation = stage().incarnation();
        assertNotNull(incarnation);
        ObjectMapper storageMapper = StorageJson.mapper();
        store.put(key, storageMapper.readValue(storageMapper.writeValueAsBytes(stage()), Stage.class));
        patch("destinationArn", ARN);
        assertEquals(incarnation, stage().incarnation());
        assertTrue(provisioner.rollbackUpdate(record));
        assertEquals(new Stage.AccessLogSettings(ARN, "external"), stage().getAccessLogSettings());
        update(FORMAT);
        update("");
        assertEquals(new Stage.AccessLogSettings(ARN, null), stage().getAccessLogSettings());
        assertEquals(incarnation, stage().incarnation());
    }

    @Test
    void deploymentCreatesIdentityOnlyForANewStage() {
        api.deleteStage(REGION, apiId, "prod");
        api.createDeployment(REGION, apiId, Map.of("stageName", "prod"));
        String incarnation = stage().incarnation();
        assertNotNull(incarnation);
        api.createDeployment(REGION, apiId, Map.of("stageName", "prod"));
        assertEquals(incarnation, stage().incarnation());
        api.createStage(REGION, apiId, Map.of("stageName", "prod", "deploymentId", "external"));
        assertNotEquals(incarnation, stage().incarnation());
    }

    @Test
    void rollingBackReplacementRetainsOldStageOwnership() throws Exception {
        update(FORMAT);
        provisioner.provision(record, props("").put("StageName", "new"),
                new ProvisionContext(engine(UnaryOperator.identity()), REGION, ACCOUNT, "stage-test", "prod",
                        event -> {}, props(FORMAT)));
        assertEquals("new", record.getPhysicalId());
        assertTrue(provisioner.rollbackUpdate(record));
        assertEquals("prod", record.getPhysicalId());
        assertEquals("$context.requestId", stage().getAccessLogSettings().format());
        update("");
        assertNull(stage().getAccessLogSettings());
    }

    @Test
    void storageFailureDoesNotPublishSettingsOrGrantOwnership() throws Exception {
        store.reject = true;
        assertThrows(IllegalStateException.class, () -> update(FORMAT));
        assertNull(stage().getAccessLogSettings());
        assertFalse(record.getAttributes().containsKey(SNAPSHOT));
        store.reject = false;
        patch("format", "$context.requestId $context.status");
        update("");
        assertEquals("$context.requestId $context.status", stage().getAccessLogSettings().format());
    }

    @Test
    void oldRollbackSnapshotLeavesAccessLogMembersUntouched() {
        patch("destinationArn", ARN);
        patch("format", "$context.requestId");
        record.getAttributes().put(SNAPSHOT, """
                {"region":"us-east-1","apiId":"%s","stageName":"prod","deploymentId":"old"}
                """.formatted(apiId));
        assertTrue(provisioner.rollbackUpdate(record));
        assertEquals("old", stage().getDeploymentId());
        assertEquals(new Stage.AccessLogSettings(ARN, "$context.requestId"), stage().getAccessLogSettings());
        assertFalse(provisioner.rollbackUpdate(record));
    }

    @ParameterizedTest
    @ValueSource(strings = {"[]", "\"not an object\"", "{\"Format\":{\"nested\":\"fixture-secret\"}}",
            "{\"DestinationArn\":[\"fixture-secret\"]}"})
    void refusesWrongLogShapesWithoutEchoingValues(String value) {
        AwsException failure = assertThrows(AwsException.class, () -> update("\"AccessLogSetting\":" + value));
        assertEquals("ValidationError", failure.getErrorCode());
        assertFalse(failure.getMessage().contains("fixture-secret"));
        assertNull(stage().getAccessLogSettings());
    }

    private void update(String settings) throws Exception {
        provisioner.provision(record, props(settings),
                new ProvisionContext(engine(UnaryOperator.identity()), REGION, ACCOUNT, "stage-test", "prod"));
    }

    private CloudFormationTemplateEngine engine(UnaryOperator<String> resolve) {
        return CloudFormationTemplateEngine.standalone(ACCOUNT, REGION, "stage-test", mapper, resolve);
    }

    private ObjectNode props(String settings) throws Exception {
        return ((ObjectNode) mapper.readTree("{" + settings + "}"))
                .put("RestApiId", apiId).put("StageName", "prod").put("DeploymentId", "dep");
    }

    private void patch(String field, String value) {
        api.updateStage(REGION, apiId, "prod", List.of(Map.of(
                "op", "replace", "path", "/accessLogSettings/" + field, "value", value)));
    }

    private Stage stage() {
        return api.getStage(REGION, apiId, "prod");
    }

    private static final class FailingStageStore extends InMemoryStorage<String, Stage> {
        private boolean reject;

        @Override
        public void put(String key, Stage value) {
            if (reject) {
                throw new IllegalStateException("stage store unavailable");
            }
            super.put(key, value);
        }
    }
}
