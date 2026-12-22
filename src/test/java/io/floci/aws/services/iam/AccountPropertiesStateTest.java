package io.floci.aws.services.iam;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.iam.model.OutboundWebIdentityFederation;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.PersistentStorage;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.core.type.TypeReference;

import java.nio.file.Path;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * What the wire tests cannot reach for the account-level singletons: that they survive a restart,
 * that one account cannot see another's, and that two racing enables cannot both succeed.
 */
class AccountPropertiesStateTest {

    private static final String ACCOUNT_A = "000000000000";
    private static final String ACCOUNT_B = "111111111111";
    /** An issuer UUID of the form {@code UUID.randomUUID()} prints, which is what can be configured. */
    private static final String FIXED_ISSUER_ID = "a1d2b0fd-1177-4468-9351-2f7a90bc1723";

    @SuppressWarnings("unchecked")
    private static Instance<RequestContext> requestContextFor(AtomicReference<String> accountId) {
        RequestContext rc = mock(RequestContext.class);
        when(rc.getAccountId()).thenAnswer(invocation -> accountId.get());
        Instance<RequestContext> inst = mock(Instance.class);
        when(inst.get()).thenReturn(rc);
        return inst;
    }

    private static IamService newService(
            StorageBackend<String, String> accountProperties,
            StorageBackend<String, String> stsPreferences,
            StorageBackend<String, OutboundWebIdentityFederation> federation,
            String defaultAccount) {
        return newService(accountProperties, stsPreferences, federation, defaultAccount, null);
    }

    /** As {@link #newService}, with the default account's issuer fixed to {@code issuerId}. */
    private static IamService newService(
            StorageBackend<String, String> accountProperties,
            StorageBackend<String, String> stsPreferences,
            StorageBackend<String, OutboundWebIdentityFederation> federation,
            String defaultAccount,
            String issuerId) {
        return new IamService(
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                accountProperties, stsPreferences, federation, new InMemoryStorage<>(),
                new RegionResolver("us-east-1", defaultAccount), false, "floci", null, issuerId,
                Map.of(), Clock.systemUTC());
    }

    private static IamService inMemory(String defaultAccount) {
        return newService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), defaultAccount);
    }

    /**
     * All three singletons survive a restart. The issuer matters most: a relying party has pinned
     * it, so losing it on restart would break verification with no way to notice from the API.
     */
    @Test
    void thePropertiesTheTokenVersionAndTheIssuerSurviveARestart(@TempDir Path dir) {
        Path propertiesFile = dir.resolve("iam-account-properties.json");
        Path stsFile = dir.resolve("iam-sts-preferences.json");
        Path federationFile = dir.resolve("iam-outbound-federation.json");

        PersistentStorage<String, String> properties =
                new PersistentStorage<>(propertiesFile, new TypeReference<>() {});
        PersistentStorage<String, String> sts =
                new PersistentStorage<>(stsFile, new TypeReference<>() {});
        PersistentStorage<String, OutboundWebIdentityFederation> federation =
                new PersistentStorage<>(federationFile, new TypeReference<>() {});
        properties.load();
        sts.load();
        federation.load();

        IamService before = newService(properties, sts, federation, ACCOUNT_A);
        before.putAccountProperties(Map.of("RoleManager/Enabled", "true"));
        before.setSecurityTokenServicePreferences("v2Token");
        String issuer = before.enableOutboundWebIdentityFederation();

        PersistentStorage<String, String> properties2 =
                new PersistentStorage<>(propertiesFile, new TypeReference<>() {});
        PersistentStorage<String, String> sts2 =
                new PersistentStorage<>(stsFile, new TypeReference<>() {});
        PersistentStorage<String, OutboundWebIdentityFederation> federation2 =
                new PersistentStorage<>(federationFile, new TypeReference<>() {});
        properties2.load();
        sts2.load();
        federation2.load();
        IamService after = newService(properties2, sts2, federation2, ACCOUNT_A);

        assertEquals(Map.of("RoleManager/Enabled", "true"), after.getAccountProperties());
        assertEquals("v2Token", after.getGlobalEndpointTokenVersion());
        assertEquals(issuer,
                after.getOutboundWebIdentityFederationInfo().getIssuerIdentifier());
        assertTrue(after.getOutboundWebIdentityFederationInfo().isEnabled());
    }

    @Test
    void oneAccountCannotSeeAnothersProperties() {
        AtomicReference<String> account = new AtomicReference<>(ACCOUNT_A);
        Instance<RequestContext> context = requestContextFor(account);
        AccountAwareStorageBackend<String> properties = new AccountAwareStorageBackend<>(
                new InMemoryStorage<>(), context, ACCOUNT_A);
        AccountAwareStorageBackend<String> sts = new AccountAwareStorageBackend<>(
                new InMemoryStorage<>(), context, ACCOUNT_A);
        AccountAwareStorageBackend<OutboundWebIdentityFederation> federation =
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), context, ACCOUNT_A);

        IamService inA = newService(properties, sts, federation, ACCOUNT_A);
        IamService inB = newService(properties, sts, federation, ACCOUNT_B);

        inA.putAccountProperties(Map.of("RoleManager/Mode", "a"));
        inA.setSecurityTokenServicePreferences("v2Token");
        String issuerA = inA.enableOutboundWebIdentityFederation();

        account.set(ACCOUNT_B);
        assertTrue(inB.getAccountProperties().isEmpty(), "B must not see A's properties");
        assertEquals("v1Token", inB.getGlobalEndpointTokenVersion(),
                "B falls back to the default rather than reading A's preference");
        assertThrows(AwsException.class, inB::getOutboundWebIdentityFederationInfo,
                "B's federation is off, whatever A did");

        // And B enabling mints its own issuer rather than inheriting A's.
        String issuerB = inB.enableOutboundWebIdentityFederation();
        assertNotEquals(issuerA, issuerB);

        account.set(ACCOUNT_A);
        assertEquals(Map.of("RoleManager/Mode", "a"), inA.getAccountProperties());
        assertEquals(issuerA,
                inA.getOutboundWebIdentityFederationInfo().getIssuerIdentifier());
    }

    /**
     * Enabling is a check-then-act on one switch, so two racing enables must not both mint an
     * issuer and both report success. Asserted by counting the winners, because an invariant
     * phrased as "the stored issuer is one of the two" passes with the lock removed too.
     */
    @Test
    void racingEnablesProduceOneWinner() throws Exception {
        for (int trial = 0; trial < 60; trial++) {
            IamService service = inMemory(ACCOUNT_A);
            int attempts = 8;
            ExecutorService pool = Executors.newFixedThreadPool(attempts);
            CountDownLatch start = new CountDownLatch(1);
            AtomicInteger enabled = new AtomicInteger();
            try {
                for (int i = 0; i < attempts; i++) {
                    pool.submit(() -> {
                        start.await();
                        try {
                            service.enableOutboundWebIdentityFederation();
                            enabled.incrementAndGet();
                        } catch (AwsException expected) {
                            // FeatureEnabled for the losers, which is the point.
                        }
                        return null;
                    });
                }
                start.countDown();
                pool.shutdown();
                assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS), "trial did not finish");
            } finally {
                pool.shutdownNow();
            }
            assertEquals(1, enabled.get(),
                    "trial " + trial + ": exactly one enable should have succeeded");
        }
    }

    /** The issuer is minted once: a disable and re-enable returns the same URL. */
    @Test
    void theIssuerIsStableAcrossADisableAndReEnable() {
        IamService service = inMemory(ACCOUNT_A);
        String first = service.enableOutboundWebIdentityFederation();
        service.disableOutboundWebIdentityFederation();
        assertThrows(AwsException.class, service::getOutboundWebIdentityFederationInfo);
        assertEquals(first, service.enableOutboundWebIdentityFederation());
    }

    /**
     * The configured UUID is what the default account's enable reports, which is the whole point of
     * the setting: a stack can name the issuer, and the key set route the same UUID keys, to a
     * relying party before a token has ever been minted.
     */
    @Test
    void aConfiguredIssuerIdFixesTheDefaultAccountsIssuer() {
        IamService service = newService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), ACCOUNT_A, FIXED_ISSUER_ID);

        assertEquals("https://" + FIXED_ISSUER_ID + ".tokens.sts.global.api.aws",
                service.enableOutboundWebIdentityFederation());
    }

    /**
     * Another account keeps minting its own issuer while one account's is fixed. The routes a relying
     * party fetches resolve an issuer back to its account by that UUID alone, so an issuer two
     * accounts shared would have one's token verified against the other's keys.
     */
    @Test
    void aConfiguredIssuerIdLeavesAnotherAccountsIssuerMinted() {
        AtomicReference<String> account = new AtomicReference<>(ACCOUNT_A);
        AccountAwareStorageBackend<OutboundWebIdentityFederation> federation =
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), requestContextFor(account), ACCOUNT_A);
        IamService service = newService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                federation, ACCOUNT_A, FIXED_ISSUER_ID);

        assertEquals("https://" + FIXED_ISSUER_ID + ".tokens.sts.global.api.aws",
                service.enableOutboundWebIdentityFederation());

        account.set(ACCOUNT_B);
        assertNotEquals("https://" + FIXED_ISSUER_ID + ".tokens.sts.global.api.aws",
                service.enableOutboundWebIdentityFederation());
        assertEquals(ACCOUNT_A, service.findOutboundWebIdentityIssuer(FIXED_ISSUER_ID)
                .orElseThrow().accountId(), "the fixed issuer must belong to one account only");
    }

    /** A setting of nothing is no setting, so the issuer is minted as it was before the setting. */
    @Test
    void aBlankIssuerIdMintsAnIssuerOfItsOwn() {
        String issuer = newService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), ACCOUNT_A, "  ").enableOutboundWebIdentityFederation();

        assertNotEquals("https://" + FIXED_ISSUER_ID + ".tokens.sts.global.api.aws", issuer);
        assertTrue(issuer.startsWith("https://"), issuer);
    }

    /**
     * Startup refuses an issuer id outside the form IAM mints, since an issuer in another form has
     * no routes: a relying party configured with it finds nothing. A value in uppercase, which is
     * what most UUID tools print, is the likely mistake.
     */
    @Test
    void seedDefaultsRefusesAnIssuerIdIAMWouldNotMint() {
        for (String configured : new String[] {"not-an-issuer",
                "A1D2B0FD-1177-4468-9351-2F7A90BC1723", "a1d2b0fd-1177-4468-9351-2f7a90bc172"}) {
            IamService service = newService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                    new InMemoryStorage<>(), ACCOUNT_A, configured);

            IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, service::seedDefaults);

            assertTrue(ex.getMessage().contains("outbound-federation-issuer-id"), ex.getMessage());
            assertTrue(ex.getMessage().contains(configured), ex.getMessage());
        }
    }

    /**
     * A volume whose default account already enabled the feature keeps the issuer it minted, since
     * an issuer is minted once and outlives a disable: a setting made afterwards cannot take hold,
     * and startup has to report it rather than let an operator read it out of a discovery document
     * that never changed. Neither the enable, which answers {@code FeatureEnabled}, nor the getter
     * reaches the report the enable logs.
     */
    @Test
    void aSettingMadeAfterTheIssuerWasMintedIsIgnoredAndReportedAtStartup() {
        InMemoryStorage<String, OutboundWebIdentityFederation> federation = new InMemoryStorage<>();
        String minted = newService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                federation, ACCOUNT_A).enableOutboundWebIdentityFederation();

        IamService restarted = newService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                federation, ACCOUNT_A, FIXED_ISSUER_ID);
        restarted.seedDefaults();

        assertNotEquals("https://" + FIXED_ISSUER_ID + ".tokens.sts.global.api.aws", minted);
        assertEquals(minted, restarted.getOutboundWebIdentityFederationInfo().getIssuerIdentifier(),
                "the issuer stored before the setting stays the one the account answers with");
    }

    private static IamService inRegion(String region) {
        return new IamService(
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new RegionResolver(region, ACCOUNT_A), false, null);
    }

    /**
     * The issuer host comes from the request's partition rather than the commercial literal the
     * API Reference's example happens to show. This is the test the mistake would survive
     * otherwise: hardcoding {@code api.aws} passes everything else.
     */
    @Test
    void theIssuerHostFollowsThePartition() {
        String commercial = inRegion("us-east-1").enableOutboundWebIdentityFederation();
        String chinese = inRegion("cn-north-1").enableOutboundWebIdentityFederation();

        assertTrue(commercial.endsWith(".tokens.sts.global.api.aws"), commercial);
        assertTrue(chinese.startsWith("https://"), chinese);
        assertNotEquals(commercial.substring(commercial.indexOf(".tokens")),
                chinese.substring(chinese.indexOf(".tokens")),
                "the suffix must differ between partitions, but China gave " + chinese);
    }

    /** A request mixing namespaces is rejected whole, so nothing from it is written. */
    @Test
    void aMixedNamespaceRequestWritesNothing() {
        IamService service = inMemory(ACCOUNT_A);
        service.putAccountProperties(Map.of("RoleManager/Kept", "yes"));

        Map<String, String> mixed = new LinkedHashMap<>();
        mixed.put("RoleManager/A", "1");
        mixed.put("Other/B", "2");
        assertThrows(AwsException.class, () -> service.putAccountProperties(mixed));

        assertEquals(Map.of("RoleManager/Kept", "yes"), service.getAccountProperties(),
                "neither key of the rejected request may have landed");
    }

    /**
     * A namespace AWS does not recognise is refused with AWS's own sentence, and the account keeps
     * exactly what it held: this is the state half of that refusal, which the wire test cannot
     * reach past the response, and the divergence it exists to stop is permanent. One accepted bad
     * write leaves every later read reporting a key AWS would never have stored.
     */
    @Test
    void anUnrecognisedNamespaceWritesNothing() {
        IamService service = inMemory(ACCOUNT_A);
        service.putAccountProperties(Map.of("RoleManager/Kept", "yes"));

        AwsException refused = assertThrows(AwsException.class, () ->
                service.putAccountProperties(Map.of("NotARealProperty/Enabled", "true")));

        assertEquals("InvalidInput", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
        assertEquals("Unsupported namespace: NotARealProperty", refused.getMessage());
        assertEquals(Map.of("RoleManager/Kept", "yes"), service.getAccountProperties(),
                "the refused key may not have landed");
    }

    /**
     * A value outside what its key publishes is refused and nothing of that request is written,
     * the entry beside it included: "the service validates each value based on the property key's
     * expected type", and role manager's switch is the one property whose type is published, "a
     * value of true enables role manager; false disables it". This is the state half of that
     * refusal, which the wire test cannot see past the response.
     */
    @Test
    void aValueOutsideWhatItsKeyPublishesWritesNothing() {
        IamService service = inMemory(ACCOUNT_A);
        service.putAccountProperties(Map.of("RoleManager/Enabled", "true"));

        Map<String, String> refusedRequest = new LinkedHashMap<>();
        refusedRequest.put("RoleManager/Mode", "strict");
        refusedRequest.put("RoleManager/Enabled", "maybe");
        AwsException refused = assertThrows(AwsException.class,
                () -> service.putAccountProperties(refusedRequest));

        assertEquals("InvalidInput", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
        assertEquals("Property RoleManager/Enabled expects true or false: maybe",
                refused.getMessage());
        assertEquals(Map.of("RoleManager/Enabled", "true"), service.getAccountProperties(),
                "neither entry of the refused request may have landed, and the flag keeps its value");

        // A property with no published type takes the value as it comes.
        service.putAccountProperties(Map.of("RoleManager/Mode", "strict"));
        assertEquals("strict", service.getAccountProperties().get("RoleManager/Mode"));
    }
}
