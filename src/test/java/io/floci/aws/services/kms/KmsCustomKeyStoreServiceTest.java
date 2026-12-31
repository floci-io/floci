package io.floci.aws.services.kms;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.kms.model.KmsAlias;
import io.floci.aws.services.kms.model.KmsCustomKeyStore;
import io.floci.aws.services.kms.model.KmsKey;
import io.floci.core.storage.InMemoryStorage;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayDeque;
import java.util.List;
import java.util.Optional;
import java.util.Queue;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class KmsCustomKeyStoreServiceTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String ENDPOINT = "https://xks.example.com";
    private static final String PATH = "/kms/xks/v1";
    private static final XksProxyClient.Credential CREDENTIAL = XksTestFixtures.CREDENTIAL;

    private AccountAwareStorageBackend<KmsCustomKeyStore> stores;
    private XksProxyClient proxy;
    private Queue<Runnable> pending;
    private KmsCustomKeyStoreService service;

    @BeforeEach
    void setUp() {
        stores = AccountAwareStorageBackend.inMemory(ACCOUNT);
        proxy = mock(XksProxyClient.class);
        pending = new ArrayDeque<>();
        service = newService(new XksCredentialCipher(Optional.empty()));
    }

    private KmsCustomKeyStoreService newService(XksCredentialCipher cipher) {
        RegionResolver regions = new RegionResolver(REGION, ACCOUNT);
        KmsService kms = new KmsService(new InMemoryStorage<String, KmsKey>(), new InMemoryStorage<String, KmsAlias>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), regions);
        return new KmsCustomKeyStoreService(stores, regions, kms, cipher, proxy, pending::add);
    }

    private String create(String name, String endpoint, String path) {
        return service.create(new KmsCustomKeyStoreService.CreateRequest(name, "EXTERNAL_KEY_STORE",
                "PUBLIC_ENDPOINT", endpoint, path, CREDENTIAL), REGION);
    }

    private KmsCustomKeyStore describe(String id) {
        return service.describe(id, null, REGION, null, null).items().getFirst();
    }

    private void runPending() {
        while (!pending.isEmpty()) {
            pending.poll().run();
        }
    }

    private static void assertError(String code, Runnable call) {
        AwsException e = assertThrows(AwsException.class, call::run);
        assertEquals(code, e.getErrorCode(), e.getMessage());
    }

    @Test
    void createAnswersAnIdAndLeavesTheStoreDisconnected() {
        String id = create("store", ENDPOINT, PATH);

        assertTrue(id.matches("cks-[0-9a-f]{17}"), id);
        KmsCustomKeyStore store = describe(id);
        assertEquals("store", store.customKeyStoreName());
        assertEquals("DISCONNECTED", store.connectionState());
        assertEquals("EXTERNAL_KEY_STORE", store.customKeyStoreType());
        assertNull(store.connectionErrorCode());
        verifyNoInteractions(proxy);
    }

    @Test
    void createWithoutATypeIsACloudHsmStoreAndUnsupported() {
        assertError("UnsupportedOperationException", () -> service.create(new KmsCustomKeyStoreService.CreateRequest(
                "store", null, null, null, null, null), REGION));
    }

    @Test
    void createRefusesVpcEndpointServiceConnectivity() {
        assertError("UnsupportedOperationException", () -> service.create(new KmsCustomKeyStoreService.CreateRequest(
                "store", "EXTERNAL_KEY_STORE", "VPC_ENDPOINT_SERVICE", ENDPOINT, PATH, CREDENTIAL), REGION));
    }

    @Test
    void createRequiresEveryProxyMember() {
        AwsException e = assertThrows(AwsException.class, () -> service.create(
                new KmsCustomKeyStoreService.CreateRequest("store", "EXTERNAL_KEY_STORE", "PUBLIC_ENDPOINT", ENDPOINT,
                        PATH, null), REGION));

        assertEquals("ValidationException", e.getErrorCode());
        assertEquals("1 validation error detected: Value null at 'xksProxyAuthenticationCredential' failed to "
                + "satisfy constraint: Member must not be null", e.getMessage());
    }

    @Test
    void createRefusesAStoreBeyondTheQuota() {
        int quota = KmsRequestShapes.quota("CreateCustomKeyStore").value();
        for (int i = 0; i < quota; i++) {
            create("store-" + i, "https://xks-" + i + ".example.com", PATH);
        }

        assertError("LimitExceededException", () -> create("one-more", "https://one-more.example.com", PATH));
        assertEquals(List.of(), service.describe(null, null, "eu-west-1", null, null).items());
        service.create(new KmsCustomKeyStoreService.CreateRequest("one-more", "EXTERNAL_KEY_STORE",
                "PUBLIC_ENDPOINT", "https://one-more.example.com", PATH, CREDENTIAL), "eu-west-1");
    }

    private Response handle(String action, ObjectNode request) {
        RegionResolver regions = new RegionResolver(REGION, ACCOUNT);
        KmsService kms = new KmsService(new InMemoryStorage<String, KmsKey>(), new InMemoryStorage<String, KmsAlias>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), regions);
        return new KmsJsonHandler(kms, JacksonConfig.jsonMapper(), regions, service,
                mock(KmsAttestationDocuments.class)).handle(action, request, REGION);
    }

    private static ObjectNode createRequest(String name) {
        ObjectNode request = JacksonConfig.jsonMapper().createObjectNode()
                .put("CustomKeyStoreName", name)
                .put("CustomKeyStoreType", "EXTERNAL_KEY_STORE")
                .put("XksProxyConnectivity", "PUBLIC_ENDPOINT")
                .put("XksProxyUriEndpoint", ENDPOINT)
                .put("XksProxyUriPath", PATH);
        request.putObject("XksProxyAuthenticationCredential")
                .put("AccessKeyId", XksTestFixtures.ACCESS_KEY_ID)
                .put("RawSecretAccessKey", XksTestFixtures.SECRET);
        return request;
    }

    @Test
    void aNameIsMeasuredInCharactersNotUtf16Units() {
        String emoji = new String(Character.toChars(0x1F511));

        assertEquals(200, handle("CreateCustomKeyStore", createRequest(emoji.repeat(256))).getStatus());
        AwsException e = assertThrows(AwsException.class,
                () -> handle("CreateCustomKeyStore", createRequest(emoji.repeat(257))));
        assertEquals("ValidationException", e.getErrorCode());
        assertTrue(e.getMessage().contains("Member must have length less than or equal to 256"), e.getMessage());
    }

    @Test
    void aCredentialThatIsNoStructureIsASerializationError() {
        ObjectNode request = createRequest("store");
        request.put("XksProxyAuthenticationCredential", "not a structure");

        AwsException e = assertThrows(AwsException.class, () -> handle("CreateCustomKeyStore", request));

        assertEquals("SerializationException", e.getErrorCode());
        assertEquals("STRING_VALUE can not be converted to a structure", e.getMessage());
    }

    @Test
    void aSensitiveMemberIsRefusedWithoutItsValue() {
        ObjectNode request = createRequest("store");
        ((ObjectNode) request.path("XksProxyAuthenticationCredential")).put("RawSecretAccessKey", "tooShort");

        AwsException e = assertThrows(AwsException.class, () -> handle("CreateCustomKeyStore", request));

        assertEquals("1 validation error detected: Value at 'xksProxyAuthenticationCredential.rawSecretAccessKey' "
                + "failed to satisfy constraint: Member must have length greater than or equal to 43",
                e.getMessage());
    }

    @Test
    void createRefusesANameOrAUriAnotherStoreHas() {
        create("store", ENDPOINT, PATH);

        assertError("CustomKeyStoreNameInUseException", () -> create("store", "https://other.example.com", PATH));
        assertError("XksProxyUriInUseException", () -> create("other", ENDPOINT, PATH));
        assertError("XksProxyUriEndpointInUseException", () -> create("other", ENDPOINT, "/prefix/kms/xks/v1"));
    }

    @Test
    void aHealthyProxyConnectsTheStore() {
        when(proxy.checkHealth(eq(ENDPOINT), eq(PATH), eq(REGION), eq(CREDENTIAL), any(),
                eq("ConnectCustomKeyStore"))).thenReturn(null);
        String id = create("store", ENDPOINT, PATH);

        service.connect(id, REGION);
        assertEquals("CONNECTING", describe(id).connectionState());
        runPending();

        assertEquals("CONNECTED", describe(id).connectionState());
    }

    @Test
    void aFailedHealthCheckRecordsItsErrorCode() {
        when(proxy.checkHealth(anyString(), anyString(), anyString(), any(), any(), anyString()))
                .thenReturn("XKS_PROXY_ACCESS_DENIED");
        String id = create("store", ENDPOINT, PATH);

        service.connect(id, REGION);
        runPending();

        KmsCustomKeyStore store = describe(id);
        assertEquals("FAILED", store.connectionState());
        assertEquals("XKS_PROXY_ACCESS_DENIED", store.connectionErrorCode());
        assertError("CustomKeyStoreInvalidStateException", () -> service.connect(id, REGION));

        service.disconnect(id, REGION);
        assertEquals("DISCONNECTED", describe(id).connectionState());
        assertNull(describe(id).connectionErrorCode());
    }

    @Test
    void connectingAConnectedStoreChangesNothing() {
        String id = create("store", ENDPOINT, PATH);
        service.connect(id, REGION);
        runPending();

        service.connect(id, REGION);

        assertTrue(pending.isEmpty());
        assertEquals("CONNECTED", describe(id).connectionState());
        verify(proxy, times(1)).checkHealth(anyString(), anyString(), anyString(), any(), any(), anyString());
    }

    @Test
    void aDisconnectWhileTheCheckRunsWins() {
        String id = create("store", ENDPOINT, PATH);
        service.connect(id, REGION);

        service.disconnect(id, REGION);
        runPending();

        assertEquals("DISCONNECTED", describe(id).connectionState());
    }

    @Test
    void aStaleAttemptDoesNotOverwriteANewerOne() {
        when(proxy.checkHealth(anyString(), anyString(), anyString(), any(), any(), anyString()))
                .thenReturn("XKS_PROXY_TIMED_OUT", (String) null);
        String id = create("store", ENDPOINT, PATH);
        service.connect(id, REGION);
        Runnable first = pending.poll();
        service.disconnect(id, REGION);
        service.connect(id, REGION);

        first.run();
        assertEquals("CONNECTING", describe(id).connectionState());
        runPending();

        assertEquals("CONNECTED", describe(id).connectionState());
    }

    @Test
    void anAttemptCutShortResumesWhenTheStoreIsRead() {
        String id = create("store", ENDPOINT, PATH);
        service.connect(id, REGION);
        pending.clear();

        KmsCustomKeyStoreService restarted = newService(new XksCredentialCipher(Optional.empty()));
        restarted.describe(null, null, REGION, null, null);
        runPending();

        assertEquals("CONNECTED", describe(id).connectionState());
    }

    @Test
    void disconnectRefusesADisconnectedStore() {
        String id = create("store", ENDPOINT, PATH);

        assertError("CustomKeyStoreInvalidStateException", () -> service.disconnect(id, REGION));
    }

    @Test
    void deleteNeedsADisconnectedStore() {
        String id = create("store", ENDPOINT, PATH);
        service.connect(id, REGION);
        runPending();

        assertError("CustomKeyStoreInvalidStateException", () -> service.delete(id, REGION));
        service.disconnect(id, REGION);
        service.delete(id, REGION);

        assertError("CustomKeyStoreNotFoundException", () -> service.describe(id, null, REGION, null, null));
    }

    @Test
    void aConnectedStoreTakesANewNamePathAndCredentialButNotANewEndpoint() {
        String id = create("store", ENDPOINT, PATH);
        service.connect(id, REGION);
        runPending();
        XksProxyClient.Credential rotated = new XksProxyClient.Credential("ZYXWVUTSRQPONMLKJIHG", "x".repeat(43));

        service.update(new KmsCustomKeyStoreService.UpdateRequest(id, "renamed", null, null, "/v2/kms/xks/v2",
                rotated), REGION);
        assertError("CustomKeyStoreInvalidStateException", () -> service.update(
                new KmsCustomKeyStoreService.UpdateRequest(id, null, null, "https://moved.example.com", null, null),
                REGION));

        KmsCustomKeyStore store = describe(id);
        assertEquals("renamed", store.customKeyStoreName());
        assertEquals("/v2/kms/xks/v2", store.uriPath());
        assertEquals("ZYXWVUTSRQPONMLKJIHG", store.accessKeyId());
        assertEquals(ENDPOINT, store.uriEndpoint());
    }

    @Test
    void updateRefusesANameAnotherStoreHas() {
        create("first", ENDPOINT, PATH);
        String second = create("second", "https://second.example.com", PATH);

        assertError("CustomKeyStoreNameInUseException", () -> service.update(
                new KmsCustomKeyStoreService.UpdateRequest(second, "first", null, null, null, null), REGION));
    }

    @Test
    void describeFiltersByNameAndPages() {
        create("a", "https://a.example.com", PATH);
        create("b", "https://b.example.com", PATH);
        create("c", "https://c.example.com", PATH);

        assertEquals("b", service.describe(null, "b", REGION, null, null).items().getFirst().customKeyStoreName());
        assertError("CustomKeyStoreNotFoundException", () -> service.describe(null, "missing", REGION, null, null));
        KmsService.Page<KmsCustomKeyStore> first = service.describe(null, null, REGION, null, 2);
        assertEquals(2, first.items().size());
        assertTrue(first.truncated());
        KmsService.Page<KmsCustomKeyStore> second = service.describe(null, null, REGION, first.nextMarker(), 2);
        assertEquals(1, second.items().size());
        assertFalse(second.truncated());
        assertError("InvalidMarkerException", () -> service.describe(null, "a", REGION, first.nextMarker(), 2));
    }

    @Test
    void storesAreScopedToTheirRegion() {
        String id = create("store", ENDPOINT, PATH);

        assertEquals(List.of(), service.describe(null, null, "eu-west-1", null, null).items());
        assertError("CustomKeyStoreNotFoundException", () -> service.connect(id, "eu-west-1"));
    }

    @Test
    void theSecretIsSealedWhenAKeyIsSetAndOpenedForTheCheck() {
        String key = XksTestFixtures.base64Key(0);
        service = newService(new XksCredentialCipher(Optional.of(key)));
        String id = create("store", ENDPOINT, PATH);

        String sealed = stores.getForAccount(ACCOUNT, REGION + "::" + id).orElseThrow().sealedSecretAccessKey();
        assertTrue(sealed.startsWith(XksCredentialCipher.SEALED_PREFIX), sealed);
        service.connect(id, REGION);
        runPending();

        verify(proxy).checkHealth(eq(ENDPOINT), eq(PATH), eq(REGION), eq(CREDENTIAL), any(), anyString());
    }

    @Test
    void aSecretThatCannotBeOpenedFailsTheConnection() {
        String key = XksTestFixtures.base64Key(0);
        service = newService(new XksCredentialCipher(Optional.of(key)));
        String id = create("store", ENDPOINT, PATH);
        service = newService(new XksCredentialCipher(Optional.empty()));

        service.connect(id, REGION);
        runPending();

        assertEquals("FAILED", describe(id).connectionState());
        assertEquals("INTERNAL_ERROR", describe(id).connectionErrorCode());
        verifyNoInteractions(proxy);
    }

    @Test
    void clearRemovesEveryStore() {
        create("store", ENDPOINT, PATH);

        service.clear();

        assertEquals(List.of(), service.describe(null, null, REGION, null, null).items());
    }
}
