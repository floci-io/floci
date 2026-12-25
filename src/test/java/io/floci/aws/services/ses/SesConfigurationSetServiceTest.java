package io.floci.aws.services.ses;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.ses.model.ConfigurationSet;
import io.floci.aws.services.ses.model.ConfigurationSetListManagementOptions;
import io.floci.aws.services.ses.model.ContactListOptions;
import io.floci.aws.services.ses.model.DeliveryOptions;
import io.floci.aws.services.ses.model.MessageSecurityOptions;
import io.floci.aws.services.ses.model.MessageThreading;
import io.floci.aws.services.ses.model.SigningScheme;
import io.floci.aws.services.ses.model.Tag;
import io.floci.aws.services.ses.model.TrackingOptions;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.PersistentStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.core.type.TypeReference;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * Unit test for the extracted configuration-set domain: store ownership, key derivation and name
 * validation, CRUD semantics, and the find/save escape hatches the facade's cross-domain
 * orchestration relies on. The option setters and event destinations keep their coverage in the
 * existing facade-level unit and integration tests, which now exercise them through the delegation.
 */
class SesConfigurationSetServiceTest {

    private static final String REGION = "us-east-1";
    private SesConfigurationSetService service;

    private static ConfigurationSet cs(String name) {
        ConfigurationSet cs = new ConfigurationSet();
        cs.setName(name);
        return cs;
    }

    @BeforeEach
    void setUp() {
        service = new SesConfigurationSetService(new InMemoryStorage<>(), mock(SesEventPublisher.class),
                new RegionResolver(REGION, "000000000000"));
    }

    @Test
    void create_get_roundTrips_andStampsTimestamp() {
        service.create(cs("my-cs"), REGION);
        ConfigurationSet got = service.get("my-cs", REGION);
        assertEquals("my-cs", got.getName());
        assertTrue(got.getCreatedTimestamp() != null);
    }

    @Test
    void create_duplicateThrows() {
        service.create(cs("my-cs"), REGION);
        AwsException e = assertThrows(AwsException.class, () -> service.create(cs("my-cs"), REGION));
        assertEquals("ConfigurationSetAlreadyExists", e.getErrorCode());
    }

    @Test
    void get_missingThrows_withV1Code() {
        AwsException e = assertThrows(AwsException.class, () -> service.get("ghost", REGION));
        assertEquals("ConfigurationSetDoesNotExist", e.getErrorCode());
        assertEquals("Configuration set <ghost> does not exist.", e.getMessage());
    }

    @Test
    void list_isPerRegion_sortedByName() {
        service.create(cs("b-cs"), REGION);
        service.create(cs("a-cs"), REGION);
        service.create(cs("other"), "eu-west-1");
        // Creation time no longer decides the order, so pin b-cs as the older one and expect the
        // name order regardless.
        stampCreated("b-cs", Instant.parse("2026-01-01T00:00:00Z"));
        stampCreated("a-cs", Instant.parse("2026-01-02T00:00:00Z"));
        List<ConfigurationSet> list = service.list(REGION);
        assertEquals(List.of("a-cs", "b-cs"), list.stream().map(ConfigurationSet::getName).toList());
    }

    private void stampCreated(String name, Instant timestamp) {
        ConfigurationSet loaded = service.find(name, REGION).orElseThrow();
        loaded.setCreatedTimestamp(timestamp);
        service.save(loaded, REGION);
    }

    @Test
    void findAndSave_backTheFacadeOrchestration_removeDeletes() {
        assertTrue(service.find("my-cs", REGION).isEmpty());
        service.create(cs("my-cs"), REGION);
        ConfigurationSet loaded = service.find("my-cs", REGION).orElseThrow();
        loaded.setSendingEnabled(false);
        service.save(loaded, REGION);
        assertEquals(false, service.get("my-cs", REGION).getSendingEnabled());

        service.remove("my-cs", REGION);
        assertTrue(service.find("my-cs", REGION).isEmpty());
    }

    @Test
    void nameValidation_guardsKeysAndTenantGate() {
        AwsException e = assertThrows(AwsException.class, () -> service.get("bad name!", REGION));
        assertEquals("InvalidParameterValue", e.getErrorCode());
        assertTrue(SesConfigurationSetService.isValidName("my-cs"));
        assertFalse(SesConfigurationSetService.isValidName("bad name!"));
        assertFalse(SesConfigurationSetService.isValidName(null));
    }

    @Test
    void tagOps_lifecycle_notFoundMessage() {
        service.create(cs("my-cs"), REGION);
        service.tag("my-cs", REGION, List.of(new Tag("team", "floci"), new Tag("env", "dev")));
        assertEquals(2, service.listTags("my-cs", REGION).size());

        // Re-tagging an existing key replaces its value; untagging a missing key is a silent success.
        service.tag("my-cs", REGION, List.of(new Tag("env", "prod")));
        service.untag("my-cs", REGION, List.of("team", "ghost-key"));
        List<Tag> tags = service.listTags("my-cs", REGION);
        assertEquals(1, tags.size());
        assertEquals("env", tags.get(0).key());
        assertEquals("prod", tags.get(0).value());

        AwsException e = assertThrows(AwsException.class, () -> service.listTags("ghost", REGION));
        assertEquals("No ConfigurationSet present with name: ghost", e.getMessage());
    }

    @Test
    void validateTrackingOptions_orderAndPredicate() {
        TrackingOptions blankDomain = new TrackingOptions();
        blankDomain.setCustomRedirectDomain(" ");
        assertEquals("CustomRedirectDomain must be specified.",
                assertThrows(AwsException.class, () -> service.validateTrackingOptions(
                        blankDomain, domain -> true)).getMessage());

        TrackingOptions unverified = new TrackingOptions();
        unverified.setCustomRedirectDomain("example.com");
        assertEquals("Domain <example.com> is not verified under this account.",
                assertThrows(AwsException.class, () -> service.validateTrackingOptions(
                        unverified, domain -> false)).getMessage());

        // The verified-domain probe is injected; a passing predicate reaches the enum check.
        TrackingOptions badPolicy = new TrackingOptions();
        badPolicy.setCustomRedirectDomain("example.com");
        badPolicy.setHttpsPolicy("BOGUS");
        assertTrue(assertThrows(AwsException.class, () -> service.validateTrackingOptions(
                badPolicy, domain -> true)).getMessage().contains("httpsPolicy"));

        badPolicy.setHttpsPolicy("REQUIRE");
        service.validateTrackingOptions(badPolicy, domain -> true);
        service.validateTrackingOptions(null, domain -> { throw new AssertionError("not called"); });
    }

    @Test
    void setDeliveryOptions_omittedSharedPoolDeliveryModeKeepsStoredValue() {
        service.create(cs("my-cs"), REGION);
        DeliveryOptions regional = new DeliveryOptions();
        regional.setSharedPoolDeliveryMode("REGIONAL");
        regional.setTlsPolicy("REQUIRE");
        service.setDeliveryOptions("my-cs", regional, REGION, pool -> true);

        DeliveryOptions tlsOnly = new DeliveryOptions();
        tlsOnly.setTlsPolicy("OPTIONAL");
        service.setDeliveryOptions("my-cs", tlsOnly, REGION, pool -> true);
        DeliveryOptions stored = service.get("my-cs", REGION).getDeliveryOptions();
        assertEquals("OPTIONAL", stored.getTlsPolicy());
        assertEquals("REGIONAL", stored.getSharedPoolDeliveryMode());

        service.setDeliveryOptions("my-cs", null, REGION, pool -> true);
        stored = service.get("my-cs", REGION).getDeliveryOptions();
        assertNull(stored.getTlsPolicy());
        assertEquals("REGIONAL", stored.getSharedPoolDeliveryMode());

        DeliveryOptions global = new DeliveryOptions();
        global.setSharedPoolDeliveryMode("GLOBAL");
        service.setDeliveryOptions("my-cs", global, REGION, pool -> true);
        assertEquals("GLOBAL", service.get("my-cs", REGION).getDeliveryOptions().getSharedPoolDeliveryMode());
    }

    @Test
    void setDeliveryOptions_withoutStoredModeClearsAsBefore() {
        service.create(cs("my-cs"), REGION);
        DeliveryOptions tls = new DeliveryOptions();
        tls.setTlsPolicy("REQUIRE");
        service.setDeliveryOptions("my-cs", tls, REGION, pool -> true);

        service.setDeliveryOptions("my-cs", null, REGION, pool -> true);
        assertNull(service.get("my-cs", REGION).getDeliveryOptions());
    }

    @Test
    void validateDeliveryOptions_rejectsUnknownSharedPoolDeliveryMode() {
        DeliveryOptions bad = new DeliveryOptions();
        bad.setSharedPoolDeliveryMode("EVERYWHERE");
        assertTrue(assertThrows(AwsException.class, () -> service.validateDeliveryOptions(bad, pool -> true))
                .getMessage().contains("enum value set: [GLOBAL, REGIONAL, ACCOUNT]"));

        DeliveryOptions account = new DeliveryOptions();
        account.setSharedPoolDeliveryMode("ACCOUNT");
        service.validateDeliveryOptions(account, pool -> true);
    }

    @Test
    void validateDeliveryOptions_orderAndPredicate() {
        DeliveryOptions badTls = new DeliveryOptions();
        badTls.setTlsPolicy("BOGUS");
        assertTrue(assertThrows(AwsException.class, () -> service.validateDeliveryOptions(
                badTls, pool -> true)).getMessage().contains("tlsPolicy"));

        DeliveryOptions missingPool = new DeliveryOptions();
        missingPool.setSendingPoolName("ghost-pool");
        assertEquals("SendingPool <ghost-pool> doesn't exist",
                assertThrows(AwsException.class, () -> service.validateDeliveryOptions(
                        missingPool, pool -> false)).getMessage());
        service.validateDeliveryOptions(missingPool, pool -> true);

        DeliveryOptions tooFast = new DeliveryOptions();
        tooFast.setMaxDeliverySeconds(299L);
        assertTrue(assertThrows(AwsException.class, () -> service.validateDeliveryOptions(
                tooFast, pool -> true)).getMessage().contains("greater than or equal to 300"));
    }

    @Test
    void requireVerifiedRedirectDomain_nullBlankUnverified() {
        assertTrue(assertThrows(AwsException.class, () -> service.requireVerifiedRedirectDomain(
                null, domain -> true)).getMessage().contains("must not be null"));
        assertEquals("At least one field of TrackingOptions must contain a value.",
                assertThrows(AwsException.class, () -> service.requireVerifiedRedirectDomain(
                        " ", domain -> true)).getMessage());
        assertEquals("Domain <example.com> is not verified under this account.",
                assertThrows(AwsException.class, () -> service.requireVerifiedRedirectDomain(
                        "example.com", domain -> false)).getMessage());
        service.requireVerifiedRedirectDomain("example.com", domain -> true);
    }

    private static void updateMessageSecurity(SesConfigurationSetService target, String name,
                                              MessageSecurityOptions options) {
        target.update(name, options, null, null, REGION, domain -> false, unused -> { });
    }

    @Test
    void contactListOptions_surviveAPersistentStorageReload(@TempDir Path dir) {
        Path file = dir.resolve("ses-config-sets.json");
        SesConfigurationSetService writer = new SesConfigurationSetService(
                new PersistentStorage<>(file, new TypeReference<Map<String, ConfigurationSet>>() {}),
                mock(SesEventPublisher.class), new RegionResolver(REGION, "000000000000"));
        writer.create(cs("list-cs"), REGION);
        writer.create(cs("none-cs"), REGION);
        writer.create(cs("unset-cs"), REGION);
        writer.update("list-cs", null, new ContactListOptions(false,
                new ConfigurationSetListManagementOptions("news", "sports")), null, REGION, domain -> false, unused -> { });
        writer.update("none-cs", null, new ContactListOptions(true, null), null, REGION, domain -> false,
                unused -> { });

        PersistentStorage<String, ConfigurationSet> reloaded =
                new PersistentStorage<>(file, new TypeReference<Map<String, ConfigurationSet>>() {});
        reloaded.load();
        SesConfigurationSetService reader = new SesConfigurationSetService(reloaded, mock(SesEventPublisher.class),
                new RegionResolver(REGION, "000000000000"));

        ContactListOptions list = reader.get("list-cs", REGION).getContactListOptions();
        assertEquals("news", list.getListManagementOptions().getContactListName());
        assertEquals("sports", list.getListManagementOptions().getTopicName());
        assertNull(list.getNoContactListOptions());
        assertEquals(Map.of(), reader.get("none-cs", REGION).getContactListOptions().getNoContactListOptions());
        assertNull(reader.get("unset-cs", REGION).getContactListOptions());
    }

    @Test
    void messageThreading_survivesAPersistentStorageReload(@TempDir Path dir) {
        Path file = dir.resolve("ses-config-sets.json");
        MessageThreading threading = new MessageThreading("DISABLED", "support", "", null);
        TrackingOptions options = new TrackingOptions();
        options.setMessageThreading(threading);
        SesConfigurationSetService writer = new SesConfigurationSetService(
                new PersistentStorage<>(file, new TypeReference<Map<String, ConfigurationSet>>() {}),
                mock(SesEventPublisher.class), new RegionResolver(REGION, "000000000000"));
        writer.create(cs("threading-cs"), REGION);
        writer.update("threading-cs", null, null, options, REGION, domain -> false, unused -> { });

        PersistentStorage<String, ConfigurationSet> reloaded =
                new PersistentStorage<>(file, new TypeReference<Map<String, ConfigurationSet>>() {});
        reloaded.load();
        SesConfigurationSetService reader = new SesConfigurationSetService(reloaded, mock(SesEventPublisher.class),
                new RegionResolver(REGION, "000000000000"));

        assertEquals(threading, reader.get("threading-cs", REGION).getTrackingOptions().getMessageThreading());
    }

    @Test
    void messageThreading_expectsThePartitionOfTheRegion() {
        TrackingOptions options = new TrackingOptions();
        options.setMessageThreading(new MessageThreading("ENABLED", null, null,
                "arn:aws:ses:us-gov-west-1:000000000000:mailmanager-rule-set/rs-abcdefghijklmnopqrstuvwx"));

        assertEquals("Invalid MessageThreading ReplyRuleSetArn, expected aws partition <aws-us-gov>.",
                assertThrows(AwsException.class, () -> service.update("my-cs", null, null, options, "us-gov-west-1",
                        domain -> false, unused -> { })).getMessage());
    }

    @Test
    void messageThreading_expectsTheDeploymentPartitionInAnUnknownRegion() {
        SesConfigurationSetService govCloud = new SesConfigurationSetService(new InMemoryStorage<>(),
                mock(SesEventPublisher.class), new RegionResolver("us-gov-west-1", "000000000000"));
        govCloud.create(cs("my-cs"), "qa-east-1");
        TrackingOptions options = new TrackingOptions();
        options.setMessageThreading(new MessageThreading("ENABLED", null, null,
                "arn:aws-us-gov:ses:qa-east-1:000000000000:mailmanager-rule-set/rs-abcdefghijklmnopqrstuvwx"));

        govCloud.update("my-cs", null, null, options, "qa-east-1", domain -> false, unused -> { });

        assertEquals(options, govCloud.get("my-cs", "qa-east-1").getTrackingOptions());
    }

    @Test
    void replaceTrackingOptions_keepsMessageThreading() {
        MessageThreading threading = new MessageThreading("DISABLED", null, null, null);
        service.create(threadingSet(threading, null, null), REGION);

        service.replaceTrackingOptions("my-cs", null, REGION);

        assertEquals(threading, service.get("my-cs", REGION).getTrackingOptions().getMessageThreading());
    }

    @Test
    void v1TrackingOptions_treatAnEmptyDomainAsNoneAndKeepTheHttpsPolicy() {
        service.create(threadingSet(new MessageThreading("DISABLED", null, null, null), "", "REQUIRE"), REGION);

        assertEquals("TrackingOptionsDoesNotExistException", assertThrows(AwsException.class,
                () -> service.deleteTrackingOptions("my-cs", REGION)).getErrorCode());
        assertEquals("TrackingOptionsDoesNotExistException", assertThrows(AwsException.class,
                () -> service.updateTrackingOptions("my-cs", "t.example.com", REGION, domain -> true)).getErrorCode());
        service.createTrackingOptions("my-cs", "t.example.com", REGION, domain -> true);

        TrackingOptions stored = service.get("my-cs", REGION).getTrackingOptions();
        assertEquals("t.example.com", stored.getCustomRedirectDomain());
        assertEquals("REQUIRE", stored.getHttpsPolicy());
        assertEquals("DISABLED", stored.getMessageThreading().status());
    }

    @Test
    void update_holdsBackAConcurrentTrackingWriteSoNeitherIsLost() throws InterruptedException {
        service.create(cs("my-cs"), REGION);
        TrackingOptions redirect = new TrackingOptions();
        redirect.setCustomRedirectDomain("t.example.com");
        Thread put = new Thread(() -> service.setTrackingOptions("my-cs", redirect, REGION, domain -> true));
        TrackingOptions options = new TrackingOptions();
        options.setMessageThreading(new MessageThreading("DISABLED", null, null, null));

        service.update("my-cs", null, new ContactListOptions(true, null), options, REGION, domain -> false,
                unused -> startAndAwaitBlockedOrDone(put));
        put.join(10_000);

        TrackingOptions stored = service.get("my-cs", REGION).getTrackingOptions();
        assertEquals("t.example.com", stored.getCustomRedirectDomain());
        assertEquals("DISABLED", stored.getMessageThreading().status());
    }

    private static void startAndAwaitBlockedOrDone(Thread thread) {
        thread.start();
        long deadline = System.nanoTime() + 10_000_000_000L;
        while (thread.getState() != Thread.State.BLOCKED && thread.isAlive() && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
    }

    private static ConfigurationSet threadingSet(MessageThreading threading, String domain, String httpsPolicy) {
        TrackingOptions options = new TrackingOptions();
        options.setCustomRedirectDomain(domain);
        options.setHttpsPolicy(httpsPolicy);
        options.setMessageThreading(threading);
        ConfigurationSet set = cs("my-cs");
        set.setTrackingOptions(options);
        return set;
    }

    @Test
    void updateMessageSecurityOptions_nullKeepsTheStoredValue() {
        service.create(cs("my-cs"), REGION);
        updateMessageSecurity(service, "my-cs",
                new MessageSecurityOptions(SigningScheme.smime("DETACHED")));

        updateMessageSecurity(service, "my-cs", null);

        assertEquals("DETACHED", service.get("my-cs", REGION).getMessageSecurityOptions()
                .getSigningScheme().getSmimeScheme().getSignatureFormat());
    }

    @Test
    void messageSecurityOptions_surviveAPersistentStorageReload(@TempDir Path dir) {
        Path file = dir.resolve("ses-config-sets.json");
        SesConfigurationSetService writer = new SesConfigurationSetService(
                new PersistentStorage<>(file, new TypeReference<Map<String, ConfigurationSet>>() {}),
                mock(SesEventPublisher.class), new RegionResolver(REGION, "000000000000"));
        writer.create(cs("smime-cs"), REGION);
        writer.create(cs("default-cs"), REGION);
        updateMessageSecurity(writer, "smime-cs",
                new MessageSecurityOptions(SigningScheme.smime("DETACHED")));
        updateMessageSecurity(writer, "default-cs",
                new MessageSecurityOptions(SigningScheme.defaultScheme()));

        PersistentStorage<String, ConfigurationSet> reloaded =
                new PersistentStorage<>(file, new TypeReference<Map<String, ConfigurationSet>>() {});
        reloaded.load();
        SesConfigurationSetService reader = new SesConfigurationSetService(reloaded, mock(SesEventPublisher.class),
                new RegionResolver(REGION, "000000000000"));

        SigningScheme smime = reader.get("smime-cs", REGION).getMessageSecurityOptions().getSigningScheme();
        assertEquals("DETACHED", smime.getSmimeScheme().getSignatureFormat());
        assertNull(smime.getDefaultScheme());
        SigningScheme defaultScheme = reader.get("default-cs", REGION).getMessageSecurityOptions().getSigningScheme();
        assertEquals(Map.of(), defaultScheme.getDefaultScheme());
        assertNull(defaultScheme.getSmimeScheme());
    }

    @Test
    void updateMessageSecurityOptions_missingSetThrowsEvenWithoutOptions() {
        AwsException e = assertThrows(AwsException.class,
                () -> updateMessageSecurity(service, "ghost", null));
        assertEquals("ConfigurationSetDoesNotExist", e.getErrorCode());
    }
}
