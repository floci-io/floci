package io.floci.aws.services.verifiedpermissions;

import com.sun.net.httpserver.HttpServer;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageBackend;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.verifiedpermissions.model.IdempotencyRecord;
import io.floci.aws.services.verifiedpermissions.model.IdentitySource;
import io.floci.aws.services.verifiedpermissions.model.Policy;
import io.floci.aws.services.verifiedpermissions.model.PolicyStore;
import io.floci.aws.services.verifiedpermissions.model.PolicyStoreAlias;
import io.floci.aws.services.verifiedpermissions.model.PolicyTemplate;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class VerifiedPermissionsServiceTest {
    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";

    /**
     * A stand-in for the Cedar sidecar that rejects every schema. These tests cover the service's
     * ordering (reject before persist), not Cedar itself; Cedar semantics are covered by
     * {@code VerifiedPermissionsIntegrationTest} against the real image.
     */
    private static HttpServer fakeCedar;
    private final ObjectMapper objectMapper = JacksonConfig.jsonMapper();
    private VerifiedPermissionsService service;

    @BeforeAll
    static void startFakeCedar() throws Exception {
        fakeCedar = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        fakeCedar.createContext("/v1/schema/validate", exchange -> {
            byte[] bytes = "{\"error\":\"entityTypes must be an object\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(400, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        fakeCedar.createContext("/v1/policy/parse", exchange -> {
            byte[] bytes = "{\"effect\":\"permit\",\"ast\":{}}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        fakeCedar.start();
    }

    @AfterAll
    static void stopFakeCedar() {
        fakeCedar.stop(0);
    }

    @BeforeEach
    void setUp() {
        StorageBackend<String, PolicyStore> policyStores = AccountAwareStorageBackend.inMemory(ACCOUNT);
        StorageBackend<String, PolicyStoreAlias> aliases = AccountAwareStorageBackend.inMemory(ACCOUNT);
        StorageBackend<String, Policy> policies = AccountAwareStorageBackend.inMemory(ACCOUNT);
        StorageBackend<String, PolicyTemplate> templates = AccountAwareStorageBackend.inMemory(ACCOUNT);
        StorageBackend<String, IdempotencyRecord> idempotency = AccountAwareStorageBackend.inMemory(ACCOUNT);
        StorageBackend<String, IdentitySource> identitySources = AccountAwareStorageBackend.inMemory(ACCOUNT);
        CedarSidecarManager manager = mock(CedarSidecarManager.class);
        when(manager.ensureReady()).thenReturn("http://127.0.0.1:" + fakeCedar.getAddress().getPort());
        CedarSidecarClient cedarClient = new CedarSidecarClient(manager, objectMapper);
        service = new VerifiedPermissionsService(policyStores, aliases, policies, templates, idempotency,
                identitySources, new RegionResolver(REGION, ACCOUNT), objectMapper, mock(KmsService.class), cedarClient);
    }

    @Test
    void policyStoreLifecycleIsAvailableAtServiceLayer() throws Exception {
        PolicyStore created = service.createPolicyStore(json("""
                {"validationSettings":{"mode":"OFF"},"description":"service-test"}
                """), REGION);

        assertEquals("OFF", created.validationMode());
        assertEquals("service-test", service.getPolicyStore(created.policyStoreId(), REGION).description());

        service.clear();

        AwsException error = assertThrows(AwsException.class,
                () -> service.getPolicyStore(created.policyStoreId(), REGION));
        assertEquals("ResourceNotFoundException", error.getErrorCode());
    }

    @Test
    void invalidCedarSchemaIsRejectedBeforePersistence() throws Exception {
        PolicyStore store = service.createPolicyStore(json("""
                {"validationSettings":{"mode":"OFF"}}
                """), REGION);

        AwsException error = assertThrows(AwsException.class, () -> service.putSchema(json("""
                {"policyStoreId":"%s","definition":{"cedarJson":"{\\"Demo\\":{\\"entityTypes\\":[]}}"}}
                """.formatted(store.policyStoreId())), REGION));

        assertEquals("ValidationException", error.getErrorCode());
        assertNull(service.getPolicyStore(store.policyStoreId(), REGION).schema());
        AwsException missing = assertThrows(AwsException.class,
                () -> service.getSchema(store.policyStoreId(), REGION));
        assertEquals("ResourceNotFoundException", missing.getErrorCode());
    }

    // Catches: CloudFormation's bare policy id, which is all its Ref carries, finding no store, or the
    // store of a policy in another Region, so the policy's update or delete goes to the wrong place.
    @Test
    void policyStoreIdOfNamesTheStoreHoldingThePolicyInTheRegion() throws Exception {
        PolicyStore store = service.createPolicyStore(json("""
                {"validationSettings":{"mode":"OFF"}}
                """), REGION);
        Policy policy = service.createPolicy(json("""
                {"policyStoreId":"%s","definition":{"static":{"statement":"permit(principal, action, resource);"}}}
                """.formatted(store.policyStoreId())), REGION);

        assertEquals(store.policyStoreId(), service.policyStoreIdOf(policy.policyId(), REGION));
        assertNull(service.policyStoreIdOf(policy.policyId(), "eu-west-1"));
        assertNull(service.policyStoreIdOf("SPnosuchpolicy", REGION));
    }

    private JsonNode json(String value) throws Exception {
        return objectMapper.readTree(value);
    }
}
