package io.floci.aws.services.apigateway;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.TlsCertificateManager;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.apigateway.model.MethodSetting;
import io.floci.aws.services.apigateway.model.Stage;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.ApiGatewayRestApiCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContext;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.ParkingStore;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

import static io.floci.aws.testing.ParkingStoreAssertions.assertOperationWaitsForParkedStore;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

class ApiGatewayStackAccessLogTest {
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String SNAPSHOT = "__FlociApiGatewayStageUpdateSnapshot";
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final StageStore store = new StageStore();
    private final StackResource record = new StackResource();
    private ApiGatewayRestApiCfnProvisioner provisioner;
    private ApiGatewayService api;
    private String apiId;

    @BeforeEach
    void setUp() {
        api = service(store);
        provisioner = new ApiGatewayRestApiCfnProvisioner(api, null, mapper);
        apiId = api.createRestApi(REGION, Map.of("name", "stage-test")).getId();
        createStage("external");
        record.setResourceType("AWS::ApiGateway::Stage");
        record.setPhysicalId("prod");
    }

    @Test
    void legacyTemplateDropsTheDeclaredMemberWithoutResolvingItsOldValue() throws Exception {
        update("""
                {"AccessLogSetting":{"Format":"{{resolve:ssm:obsolete}}"}}
                """, "{}");
        assertEquals(new Stage.AccessLogSettings("destination", null), stage().getAccessLogSettings());
    }

    @Test
    void completeOverwriteDoesNotResolveAnObsoletePriorSelector() throws Exception {
        update("""
                {"AccessLogSetting":{"Fn::Select":["{{resolve:ssm:old-index}}",[{"Format":"old"}]]}}
                """, """
                {"AccessLogSetting":{"DestinationArn":"new-destination","Format":"$context.requestId"}}
                """);
        assertEquals(new Stage.AccessLogSettings("new-destination", "$context.requestId"),
                stage().getAccessLogSettings());
    }

    @Test
    void onlyStackLogWritesTreatTheDirectEmptyObjectAsAbsent() throws Exception {
        api.updateStage(REGION, apiId, "prod", List.of(Map.of("op", "remove", "path", "/accessLogSettings"),
                Map.of("op", "replace", "path", "/accessLogSettings/format")));
        Stage.AccessLogSettings empty = new Stage.AccessLogSettings(null, null);
        assertEquals(empty, stage().getAccessLogSettings());
        record.getAttributes().put(SNAPSHOT, """
                {"region":"us-east-1","apiId":"%s","stageName":"prod","deploymentId":"dep"}
                """.formatted(apiId));
        assertTrue(provisioner.rollbackUpdate(record));
        update("{}", "{\"Description\":\"changed\"}");
        assertTrue(provisioner.rollbackUpdate(record));
        assertEquals(empty, stage().getAccessLogSettings());
        String declared = "{\"AccessLogSetting\":{\"Format\":\"$context.requestId\"}}";
        update(declared, "{}");
        assertTrue(provisioner.rollbackUpdate(record));
        assertNull(stage().getAccessLogSettings());
        update("{}", declared);
        assertEquals("$context.requestId", stage().getAccessLogSettings().format());
        assertTrue(provisioner.rollbackUpdate(record));
        assertNull(stage().getAccessLogSettings());
    }

    @Test
    void rollbackRestoresOnlyChangedFieldsOnARecreatedStageAndIsRetryable() throws Exception {
        update("{}", """
                {"AccessLogSetting":{"Format":"$context.requestId"}}
                """);
        assertEquals("$context.requestId", stage().getAccessLogSettings().format());
        api.deleteStage(REGION, apiId, "prod");
        createStage("recreated");
        api.updateStage(REGION, apiId, "prod", List.of(Map.of("op", "replace", "path", "/variables/key", "value", "value"),
                Map.of("op", "replace", "path", "/accessLogSettings/destinationArn", "value", "new")));
        store.reject = true;
        assertThrows(IllegalStateException.class, () -> provisioner.rollbackUpdate(record));
        assertEquals(new Stage.AccessLogSettings("new", "recreated"), stage().getAccessLogSettings());
        store.reject = false;
        assertTrue(provisioner.rollbackUpdate(record));
        assertEquals(new Stage.AccessLogSettings("new", "external"), stage().getAccessLogSettings());
        assertEquals("value", stage().getVariables().get("key"));
        assertFalse(provisioner.rollbackUpdate(record));
    }

    @Test
    void oldSnapshotRestoresScalarsWithoutTouchingLogs() {
        record.getAttributes().put(SNAPSHOT, """
                {"region":"us-east-1","apiId":"%s","stageName":"prod","deploymentId":"old"}
                """.formatted(apiId));
        assertTrue(provisioner.rollbackUpdate(record));
        assertEquals("old", stage().getDeploymentId());
        assertEquals(new Stage.AccessLogSettings("destination", "external"), stage().getAccessLogSettings());
    }

    @Test
    void rollbackRestoresStackMethodFieldsAndPreservesADirectEdit() throws Exception {
        api.updateStage(REGION, apiId, "prod", List.of(Map.of(
                "op", "replace", "path", "/*/*/metrics/enabled", "value", "false")));
        update("{}", """
                {"MethodSettings":[{"ResourcePath":"/*","HttpMethod":"*","MetricsEnabled":true}],
                 "AccessLogSetting":{"Format":"$context.requestId"}}
                """);
        assertTrue(stage().getMethodSettings().get("*/*").isMetricsEnabled());
        api.updateStage(REGION, apiId, "prod", List.of(Map.of(
                "op", "replace", "path", "/*/*/logging/dataTrace", "value", "true")));
        assertTrue(provisioner.rollbackUpdate(record));
        MethodSetting restored = stage().getMethodSettings().get("*/*");
        assertFalse(restored.isMetricsEnabled());
        assertTrue(restored.isDataTraceEnabled());
        assertEquals(new Stage.AccessLogSettings("destination", "external"), stage().getAccessLogSettings());
    }

    @Test
    void failedStoreDoesNotLeaveAnUntrackedLogEdit() {
        store.reject = true;
        assertThrows(IllegalStateException.class, () -> update("{}", """
                {"AccessLogSetting":{"Format":"$context.requestId"}}
                """));
        assertEquals(new Stage.AccessLogSettings("destination", "external"), stage().getAccessLogSettings());
        assertFalse(record.getAttributes().containsKey(SNAPSHOT));
    }

    @Test
    void directPatchWaitsForTheStackWriteAndBothChangesSurvive() throws Exception {
        ParkingStore<Stage> parking = new ParkingStore<>();
        ApiGatewayService local = service(parking);
        String id = local.createRestApi(REGION, Map.of("name", "overlap")).getId();
        local.createStage(REGION, id, Map.of("stageName", "prod", "deploymentId", "dep"));
        parking.parkNextWrite();
        ApiGatewayRestApiCfnProvisioner stack = new ApiGatewayRestApiCfnProvisioner(local, null, mapper);
        ObjectNode desired = props("{\"AccessLogSetting\":{\"Format\":\"$context.requestId\"}}");
        desired.put("RestApiId", id);
        ProvisionContext ctx = new ProvisionContext(engine(UnaryOperator.identity()), REGION, ACCOUNT, "overlap", "prod");
        assertOperationWaitsForParkedStore(parking, () -> stack.provision(record, desired, ctx),
                () -> local.updateStage(REGION, id, "prod", List.of(
                        Map.of("op", "replace", "path", "/variables/key", "value", "value"))));
        Stage result = local.getStage(REGION, id, "prod");
        assertEquals("value", result.getVariables().get("key"));
        assertEquals("$context.requestId", result.getAccessLogSettings().format());
    }

    private static ApiGatewayService service(StorageBackend<String, Stage> stages) {
        return new ApiGatewayService(new InMemoryStorageFactory(ACCOUNT).withStore("apigateway-stages.json", stages),
                mock(EmulatorConfig.class), mock(TlsCertificateManager.class));
    }

    private void update(String before, String after) throws Exception {
        CloudFormationTemplateEngine current = engine(UnaryOperator.identity());
        provisioner.provision(record, props(after), new ProvisionContext(current, REGION, ACCOUNT, "stage-test",
                "prod", event -> {}, props(before), null, null,
                engine(value -> { throw new AssertionError("No need to resolve an obsolete payload"); })));
    }

    private CloudFormationTemplateEngine engine(UnaryOperator<String> resolver) {
        return CloudFormationTemplateEngine.standalone(ACCOUNT, REGION, "stage-test", mapper, resolver);
    }

    private ObjectNode props(String json) throws Exception {
        return ((ObjectNode) mapper.readTree(json)).put("RestApiId", apiId).put("StageName", "prod");
    }

    private void createStage(String format) {
        api.createStage(REGION, apiId, Map.of("stageName", "prod", "deploymentId", "dep",
                "accessLogSettings", Map.of("destinationArn", "destination", "format", format)));
    }

    private Stage stage() {
        return api.getStage(REGION, apiId, "prod");
    }

    private static final class StageStore extends InMemoryStorage<String, Stage> {
        private boolean reject;

        @Override
        public void put(String key, Stage stage) {
            if (reject) {
                throw new IllegalStateException("stage store unavailable");
            }
            super.put(key, stage);
        }
    }
}
