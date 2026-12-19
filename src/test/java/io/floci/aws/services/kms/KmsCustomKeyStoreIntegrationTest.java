package io.floci.aws.services.kms;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.kms.model.ConnectionStateType;
import software.amazon.awssdk.services.kms.model.CustomKeyStoreInvalidStateException;
import software.amazon.awssdk.services.kms.model.CustomKeyStoreNameInUseException;
import software.amazon.awssdk.services.kms.model.CustomKeyStoreNotFoundException;
import software.amazon.awssdk.services.kms.model.CustomKeyStoreType;
import software.amazon.awssdk.services.kms.model.CustomKeyStoresListEntry;
import software.amazon.awssdk.services.kms.model.DescribeCustomKeyStoresResponse;
import software.amazon.awssdk.services.kms.model.KmsException;
import software.amazon.awssdk.services.kms.model.XksProxyAuthenticationCredentialType;
import software.amazon.awssdk.services.kms.model.XksProxyConnectivityType;
import software.amazon.awssdk.services.kms.model.XksProxyUriInUseException;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

@QuarkusTest
class KmsCustomKeyStoreIntegrationTest {

    private static final String SECRET = XksTestFixtures.SECRET;

    @TestHTTPResource
    URI endpoint;

    private KmsClient client() {
        return AwsTestClients.create(KmsClient.builder(), "test", Region.US_EAST_1, endpoint);
    }

    private static XksProxyAuthenticationCredentialType credential(String accessKeyId) {
        return XksProxyAuthenticationCredentialType.builder().accessKeyId(accessKeyId).rawSecretAccessKey(SECRET)
                .build();
    }

    private static String createStore(KmsClient kms, String name, String host) {
        return kms.createCustomKeyStore(b -> b.customKeyStoreName(name)
                .customKeyStoreType(CustomKeyStoreType.EXTERNAL_KEY_STORE)
                .xksProxyConnectivity(XksProxyConnectivityType.PUBLIC_ENDPOINT)
                .xksProxyUriEndpoint("https://" + host)
                .xksProxyUriPath("/kms/xks/v1")
                .xksProxyAuthenticationCredential(credential(XksTestFixtures.ACCESS_KEY_ID))).customKeyStoreId();
    }

    private static CustomKeyStoresListEntry describe(KmsClient kms, String id) {
        return kms.describeCustomKeyStores(b -> b.customKeyStoreId(id)).customKeyStores().getFirst();
    }

    /**
     * Removes the store {@code id} whatever state a failed assertion left it in, so a leftover store cannot count
     * toward the quota of the tests that run after this one.
     */
    private static void removeQuietly(KmsClient kms, String id) {
        try {
            kms.disconnectCustomKeyStore(b -> b.customKeyStoreId(id));
        } catch (CustomKeyStoreInvalidStateException | CustomKeyStoreNotFoundException expected) {
            // Already disconnected, or already deleted by the test itself.
        }
        try {
            kms.deleteCustomKeyStore(b -> b.customKeyStoreId(id));
        } catch (CustomKeyStoreNotFoundException expected) {
            // The test deleted it as part of what it checks.
        }
    }

    @Test
    void sdkManagesAnExternalKeyStoreThroughItsLifecycle() {
        String name = "xks-" + UUID.randomUUID();
        String host = "xks-" + UUID.randomUUID() + ".invalid";
        try (KmsClient kms = client()) {
            Instant before = Instant.now().minusSeconds(1);
            String id = createStore(kms, name, host);
            try {
                assertTrue(id.matches("cks-[0-9a-f]{17}"), id);

                CustomKeyStoresListEntry created = describe(kms, id);
                assertEquals(name, created.customKeyStoreName());
                assertEquals(CustomKeyStoreType.EXTERNAL_KEY_STORE, created.customKeyStoreType());
                assertEquals(ConnectionStateType.DISCONNECTED, created.connectionState());
                assertNull(created.connectionErrorCode());
                assertFalse(created.creationDate().isBefore(before.truncatedTo(ChronoUnit.SECONDS)));
                assertEquals(XksProxyConnectivityType.PUBLIC_ENDPOINT, created.xksProxyConfiguration().connectivity());
                assertEquals(XksTestFixtures.ACCESS_KEY_ID, created.xksProxyConfiguration().accessKeyId());
                assertEquals("https://" + host, created.xksProxyConfiguration().uriEndpoint());
                assertEquals("/kms/xks/v1", created.xksProxyConfiguration().uriPath());
                assertEquals(name, kms.describeCustomKeyStores(b -> b.customKeyStoreName(name)).customKeyStores()
                        .getFirst().customKeyStoreName());

                kms.connectCustomKeyStore(b -> b.customKeyStoreId(id));
                await().atMost(Duration.ofSeconds(10)).until(() ->
                        describe(kms, id).connectionState() == ConnectionStateType.FAILED);
                assertEquals("XKS_PROXY_NOT_REACHABLE", describe(kms, id).connectionErrorCodeAsString());
                assertThrows(CustomKeyStoreInvalidStateException.class,
                        () -> kms.connectCustomKeyStore(b -> b.customKeyStoreId(id)));
                assertThrows(CustomKeyStoreInvalidStateException.class,
                        () -> kms.deleteCustomKeyStore(b -> b.customKeyStoreId(id)));

                kms.disconnectCustomKeyStore(b -> b.customKeyStoreId(id));
                assertEquals(ConnectionStateType.DISCONNECTED, describe(kms, id).connectionState());
                assertNull(describe(kms, id).connectionErrorCode());

                String renamed = name + "-renamed";
                kms.updateCustomKeyStore(b -> b.customKeyStoreId(id).newCustomKeyStoreName(renamed)
                        .xksProxyUriEndpoint("https://moved-" + host).xksProxyUriPath("/tenant/kms/xks/v2")
                        .xksProxyAuthenticationCredential(credential("ZYXWVUTSRQPONMLKJIHG")));
                CustomKeyStoresListEntry updated = describe(kms, id);
                assertEquals(renamed, updated.customKeyStoreName());
                assertEquals("https://moved-" + host, updated.xksProxyConfiguration().uriEndpoint());
                assertEquals("/tenant/kms/xks/v2", updated.xksProxyConfiguration().uriPath());
                assertEquals("ZYXWVUTSRQPONMLKJIHG", updated.xksProxyConfiguration().accessKeyId());

                kms.deleteCustomKeyStore(b -> b.customKeyStoreId(id));
                assertThrows(CustomKeyStoreNotFoundException.class,
                        () -> kms.describeCustomKeyStores(b -> b.customKeyStoreId(id)));
                assertThrows(CustomKeyStoreNotFoundException.class,
                        () -> kms.connectCustomKeyStore(b -> b.customKeyStoreId(id)));
            } finally {
                removeQuietly(kms, id);
            }
        }
    }

    @Test
    void sdkSeesNameAndUriConflicts() {
        String name = "xks-" + UUID.randomUUID();
        String host = "xks-" + UUID.randomUUID() + ".invalid";
        try (KmsClient kms = client()) {
            String id = createStore(kms, name, host);
            try {
                assertThrows(CustomKeyStoreNameInUseException.class,
                        () -> createStore(kms, name, "other-" + host));
                assertThrows(XksProxyUriInUseException.class,
                        () -> createStore(kms, name + "-2", host));
            } finally {
                removeQuietly(kms, id);
            }
        }
    }

    @Test
    void sdkPagesThroughStores() {
        String prefix = "xks-page-" + UUID.randomUUID();
        try (KmsClient kms = client()) {
            String first = createStore(kms, prefix + "-1", prefix + "-1.invalid");
            String second = createStore(kms, prefix + "-2", prefix + "-2.invalid");
            try {
                DescribeCustomKeyStoresResponse page = kms.describeCustomKeyStores(b -> b.limit(1));
                assertEquals(1, page.customKeyStores().size());
                assertTrue(page.truncated());
                DescribeCustomKeyStoresResponse next = kms.describeCustomKeyStores(
                        b -> b.limit(1).marker(page.nextMarker()));
                assertNotEquals(page.customKeyStores().getFirst().customKeyStoreId(),
                        next.customKeyStores().getFirst().customKeyStoreId());
            } finally {
                removeQuietly(kms, first);
                removeQuietly(kms, second);
            }
        }
    }

    @Test
    void sdkRequestsTheModelRefusesAreValidationErrors() {
        try (KmsClient kms = client()) {
            KmsException badPath = assertThrows(KmsException.class, () -> kms.createCustomKeyStore(b -> b
                    .customKeyStoreName("xks-" + UUID.randomUUID())
                    .customKeyStoreType(CustomKeyStoreType.EXTERNAL_KEY_STORE)
                    .xksProxyConnectivity(XksProxyConnectivityType.PUBLIC_ENDPOINT)
                    .xksProxyUriEndpoint("https://xks.invalid")
                    .xksProxyUriPath("/not/an/xks/path")
                    .xksProxyAuthenticationCredential(credential(XksTestFixtures.ACCESS_KEY_ID))));
            assertEquals("ValidationException", badPath.awsErrorDetails().errorCode());
            assertTrue(badPath.getMessage().contains("'xksProxyUriPath'"), badPath.getMessage());

            KmsException shortSecret = assertThrows(KmsException.class, () -> kms.createCustomKeyStore(b -> b
                    .customKeyStoreName("xks-" + UUID.randomUUID())
                    .customKeyStoreType(CustomKeyStoreType.EXTERNAL_KEY_STORE)
                    .xksProxyConnectivity(XksProxyConnectivityType.PUBLIC_ENDPOINT)
                    .xksProxyUriEndpoint("https://xks.invalid")
                    .xksProxyUriPath("/kms/xks/v1")
                    .xksProxyAuthenticationCredential(XksProxyAuthenticationCredentialType.builder()
                            .accessKeyId(XksTestFixtures.ACCESS_KEY_ID).rawSecretAccessKey("tooShort").build())));
            assertEquals("ValidationException", shortSecret.awsErrorDetails().errorCode());
            assertTrue(shortSecret.getMessage().contains(
                    "Value at 'xksProxyAuthenticationCredential.rawSecretAccessKey' failed to satisfy constraint: "
                            + "Member must have length greater than or equal to 43"), shortSecret.getMessage());
            assertFalse(shortSecret.getMessage().contains("tooShort"));

            KmsException cloudHsm = assertThrows(KmsException.class, () -> kms.createCustomKeyStore(b -> b
                    .customKeyStoreName("hsm-" + UUID.randomUUID()).cloudHsmClusterId("cluster-1234567890a")));
            assertEquals("UnsupportedOperationException", cloudHsm.awsErrorDetails().errorCode());
        }
    }
}
