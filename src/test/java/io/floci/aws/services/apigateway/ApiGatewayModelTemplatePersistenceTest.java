package io.floci.aws.services.apigateway;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.TlsCertificateManager;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServiceConfigAccess;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.acm.AcmService;
import io.floci.aws.services.apigateway.model.ClientCertificate;
import io.floci.aws.services.apigateway.model.DocumentationVersion;
import io.floci.aws.services.apigatewayv2.ApiGatewayV2Service;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ApiGatewayModelTemplatePersistenceTest {
    private static final String REGION = "us-east-1";

    /** The factory the last {@link #services} opened: a restart stops it first, as the emulator does. */
    private StorageFactory running;

    @AfterEach
    void stopTheRunningFactory() {
        if (running != null) {
            running.shutdownAll();
        }
    }


    @Test
    void restTemplateUsesTheLatestPersistedSchemaAfterRestart(@TempDir Path directory) {
        Services first = services(directory);
        String api = first.rest().createRestApi(REGION, Map.of("name", "rest-template")).getId();
        first.rest().createModel(REGION, api, Map.of("name", "Model", "schema", schema("string")));
        String original = first.rest().getModelTemplate(REGION, api, "Model");
        Services second = services(directory);
        assertEquals(original, second.rest().getModelTemplate(REGION, api, "Model"));
        second.rest().updateModel(REGION, api, "Model",
                List.of(Map.of("op", "replace", "path", "/schema", "value", schema("boolean"))));
        Services restarted = services(directory);
        assertNotEquals(original, restarted.rest().getModelTemplate(REGION, api, "Model"));
        restarted.rest().deleteModel(REGION, api, "Model");
        assertEquals(404, assertThrows(AwsException.class,
                () -> services(directory).rest().getModelTemplate(REGION, api, "Model")).getHttpStatus());
    }

    @Test
    void webSocketTemplateUsesTheLatestPersistedSchemaAfterRestart(@TempDir Path directory) {
        Services first = services(directory);
        String api = first.socket().createApi(REGION, Map.of("name", "socket-template", "protocolType", "WEBSOCKET",
                "routeSelectionExpression", "$request.body.action")).getApiId();
        String model = first.socket().createModel(REGION, api,
                Map.of("name", "Model", "schema", schema("string"))).getModelId();
        String original = first.socket().getModelTemplate(REGION, api, model);
        Services second = services(directory);
        assertEquals(original, second.socket().getModelTemplate(REGION, api, model));
        second.socket().updateModel(REGION, api, model, Map.of("schema", schema("boolean")));
        Services restarted = services(directory);
        assertNotEquals(original, restarted.socket().getModelTemplate(REGION, api, model));
        restarted.socket().deleteModel(REGION, api, model);
        assertEquals(404, assertThrows(AwsException.class,
                () -> services(directory).socket().getModelTemplate(REGION, api, model)).getHttpStatus());
    }

    @Test
    void certificatesAndDocumentationVersionsSurviveARestart(@TempDir Path directory) {
        Services started = services(directory);
        ApiGatewayService first = started.rest();
        String certificate = started.certificates().generate(REGION, "backend", Map.of("team", "data")).id();
        String api = first.createRestApi(REGION, Map.of("name", "documented")).getId();
        first.createDocumentationPart(REGION, api, Map.of("location", Map.of("type", "API"), "properties", "{}"));
        DocumentationVersion version =
                first.createDocumentationVersion(REGION, api, Map.of("documentationVersion", "1.0"));

        Services restarted = services(directory);
        ClientCertificate read = restarted.certificates().get(REGION, certificate);
        assertEquals("backend", read.description());
        assertEquals(Map.of("team", "data"), read.tags());
        DocumentationVersion restored = restarted.rest().getDocumentationVersion(REGION, api, "1.0");
        assertEquals(version.createdDate(), restored.createdDate());
        assertEquals("API", restored.parts().getFirst().getLocation().get("type"));
    }

    private static String schema(String type) {
        return "{\"type\":\"object\",\"properties\":{\"value\":{\"type\":\"" + type + "\"}}}";
    }

    private Services services(Path directory) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.storage().persistentPath()).thenReturn(directory.toString());
        when(config.storage().wal().compactionIntervalMs()).thenReturn(3_600_000L);
        when(config.defaultAccountId()).thenReturn("000000000000");
        ServiceConfigAccess access = mock(ServiceConfigAccess.class);
        when(access.storageMode(anyString())).thenReturn("persistent");
        if (running != null) {
            running.shutdownAll();
        }
        StorageFactory storage = new StorageFactory(config, access);
        running = storage;
        RegionResolver regions = new RegionResolver(REGION, "000000000000");
        ApiGatewayV2Service socket = new ApiGatewayV2Service(storage, config, regions);
        ApiGatewayClientCertificateService certificates =
                new ApiGatewayClientCertificateService(storage, mock(AcmService.class), Clock.systemUTC());
        ApiGatewayService rest = new ApiGatewayService(storage, config, mock(TlsCertificateManager.class),
                regions, socket, certificates, Clock.systemUTC());
        return new Services(rest, socket, certificates);
    }

    private record Services(ApiGatewayService rest, ApiGatewayV2Service socket,
                            ApiGatewayClientCertificateService certificates) {}
}
