package io.floci.aws.services.rolesanywhere;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.rolesanywhere.model.AttributeMapping;
import io.floci.aws.services.rolesanywhere.model.Crl;
import io.floci.aws.services.rolesanywhere.model.NotificationSettingDetail;
import io.floci.aws.services.rolesanywhere.model.Profile;
import io.floci.aws.services.rolesanywhere.model.Subject;
import io.floci.aws.services.rolesanywhere.model.TrustAnchor;
import io.floci.aws.testing.DmsTestCertificate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RolesAnywhereServiceTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String TEST_CERTIFICATE_PEM = DmsTestCertificate.PEM;

    private RolesAnywhereService service;

    @BeforeEach
    void setUp() {
        RegionResolver regionResolver = new RegionResolver(REGION, ACCOUNT);
        AccountAwareStorageBackend<TrustAnchor> anchors = AccountAwareStorageBackend.inMemory(ACCOUNT);
        AccountAwareStorageBackend<Profile> profiles = AccountAwareStorageBackend.inMemory(ACCOUNT);
        AccountAwareStorageBackend<Crl> crls = AccountAwareStorageBackend.inMemory(ACCOUNT);
        AccountAwareStorageBackend<Subject> subjects = AccountAwareStorageBackend.inMemory(ACCOUNT);
        service = new RolesAnywhereService(anchors, profiles, crls, subjects, regionResolver);
    }

    @Test
    void trustAnchorLifecycleAndNotificationSettings() {
        ObjectNode req = trustAnchorRequest("my-anchor");
        TrustAnchor created = service.createTrustAnchor(req, REGION);
        assertNotNull(created.getTrustAnchorId());
        assertTrue(created.getTrustAnchorArn().contains(":trust-anchor/" + created.getTrustAnchorId()));
        assertFalse(created.isEnabled());
        assertEquals(2, created.getNotificationSettings().size());
        for (NotificationSettingDetail detail : created.getNotificationSettings()) {
            assertEquals(45, detail.getThreshold());
            assertEquals("ALL", detail.getChannel());
            assertEquals(ServicePrincipals.of("rolesanywhere"), detail.getConfiguredBy());
        }

        TrustAnchor enabled = service.enableTrustAnchor(created.getTrustAnchorId(), REGION);
        assertTrue(enabled.isEnabled());

        TrustAnchor disabled = service.disableTrustAnchor(created.getTrustAnchorId(), REGION);
        assertFalse(disabled.isEnabled());

        ObjectNode updateReq = MAPPER.createObjectNode().put("name", "renamed-anchor");
        TrustAnchor updated = service.updateTrustAnchor(created.getTrustAnchorId(), updateReq, REGION);
        assertEquals("renamed-anchor", updated.getName());

        ObjectNode putNotif = MAPPER.createObjectNode();
        putNotif.put("trustAnchorId", created.getTrustAnchorId());
        ArrayNode settings = putNotif.putArray("notificationSettings");
        settings.addObject()
                .put("enabled", true)
                .put("event", "CA_CERTIFICATE_EXPIRY")
                .put("threshold", 15);
        TrustAnchor withCustom = service.putNotificationSettings(putNotif, REGION);
        NotificationSettingDetail caSetting = withCustom.getNotificationSettings().stream()
                .filter(s -> "CA_CERTIFICATE_EXPIRY".equals(s.getEvent()))
                .findFirst().orElseThrow();
        assertEquals(15, caSetting.getThreshold());
        assertEquals(ACCOUNT, caSetting.getConfiguredBy());

        ObjectNode resetNotif = MAPPER.createObjectNode();
        resetNotif.put("trustAnchorId", created.getTrustAnchorId());
        resetNotif.putArray("notificationSettingKeys").addObject().put("event", "CA_CERTIFICATE_EXPIRY");
        TrustAnchor reset = service.resetNotificationSettings(resetNotif, REGION);
        NotificationSettingDetail resetCa = reset.getNotificationSettings().stream()
                .filter(s -> "CA_CERTIFICATE_EXPIRY".equals(s.getEvent()))
                .findFirst().orElseThrow();
        assertEquals(45, resetCa.getThreshold());
        assertEquals(ServicePrincipals.of("rolesanywhere"), resetCa.getConfiguredBy());

        service.deleteTrustAnchor(created.getTrustAnchorId(), REGION);
        AwsException ex = assertThrows(AwsException.class,
                () -> service.getTrustAnchor(created.getTrustAnchorId(), REGION));
        assertEquals("ResourceNotFoundException", ex.getErrorCode());
    }

    @Test
    void profileLifecycleAndAttributeMappings() {
        ObjectNode req = MAPPER.createObjectNode().put("name", "my-profile");
        req.putArray("roleArns").add("arn:aws:iam::000000000000:role/Demo");
        req.put("durationSeconds", 1800);

        Profile created = service.createProfile(req, REGION);
        assertEquals(1800, created.getDurationSeconds());
        assertFalse(created.isEnabled());
        int defaults = created.getAttributeMappings().size();

        ObjectNode mappingReq = MAPPER.createObjectNode().put("certificateField", "x509Subject");
        ArrayNode rules = mappingReq.putArray("mappingRules");
        rules.addObject().put("specifier", "CN");
        rules.addObject().put("specifier", "OU");
        Profile mapped = service.putAttributeMapping(created.getProfileId(), mappingReq, REGION);
        assertEquals(defaults, mapped.getAttributeMappings().size());
        AttributeMapping mapping = mappingOf(mapped, "x509Subject");
        assertEquals(2, mapping.getMappingRules().size());

        Profile partialDelete = service.deleteAttributeMapping(
                created.getProfileId(), "x509Subject", List.of("OU"), REGION);
        assertEquals(1, mappingOf(partialDelete, "x509Subject").getMappingRules().size());
        assertEquals("CN", mappingOf(partialDelete, "x509Subject").getMappingRules().getFirst().getSpecifier());

        Profile fullDelete = service.deleteAttributeMapping(
                created.getProfileId(), "x509Subject", List.of(), REGION);
        assertNull(mappingOf(fullDelete, "x509Subject"));
        assertEquals(defaults - 1, fullDelete.getAttributeMappings().size());

        assertTrue(service.enableProfile(created.getProfileId(), REGION).isEnabled());
        assertFalse(service.disableProfile(created.getProfileId(), REGION).isEnabled());

        service.deleteProfile(created.getProfileId(), REGION);
        assertThrows(AwsException.class, () -> service.getProfile(created.getProfileId(), REGION));
    }

    @Test
    void crlLifecycleAndTags() {
        TrustAnchor anchor = service.createTrustAnchor(trustAnchorRequest("crl-anchor"), REGION);
        String crlData = Base64.getEncoder().encodeToString("sample-crl".getBytes(StandardCharsets.UTF_8));
        ObjectNode req = MAPPER.createObjectNode()
                .put("name", "my-crl")
                .put("crlData", crlData)
                .put("trustAnchorArn", anchor.getTrustAnchorArn());
        req.putArray("tags").addObject().put("key", "env").put("value", "dev");

        Crl created = service.importCrl(req, REGION);
        assertEquals(crlData, created.getCrlData());
        assertEquals(Map.of("env", "dev"), service.listTagsForResource(created.getCrlArn()));

        ArrayNode extraTags = MAPPER.createArrayNode();
        extraTags.addObject().put("key", "team").put("value", "sec");
        service.tagResource(created.getCrlArn(), extraTags);
        assertEquals(2, service.listTagsForResource(created.getCrlArn()).size());

        service.untagResource(created.getCrlArn(), List.of("env"));
        assertEquals(Map.of("team", "sec"), service.listTagsForResource(created.getCrlArn()));

        assertTrue(service.enableCrl(created.getCrlId(), REGION).isEnabled());
        assertFalse(service.disableCrl(created.getCrlId(), REGION).isEnabled());

        service.deleteCrl(created.getCrlId(), REGION);
        assertThrows(AwsException.class, () -> service.getCrl(created.getCrlId(), REGION));
    }

    @Test
    void subjectsListEmptyAndGetMissingThrows404() {
        RolesAnywhereService.Page<Subject> page = service.listSubjects(REGION, null, null);
        assertTrue(page.items().isEmpty());
        assertNull(page.nextToken());
        AwsException ex = assertThrows(AwsException.class, () -> service.getSubject("missing-id", REGION));
        assertEquals(404, ex.getHttpStatus());
    }

    @Test
    void validationRejectsBadDurationAndMissingTrustAnchorForCrl() {
        ObjectNode badProfile = MAPPER.createObjectNode().put("name", "bad");
        badProfile.putArray("roleArns").add("arn:aws:iam::000000000000:role/Demo");
        badProfile.put("durationSeconds", 100);
        AwsException durEx = assertThrows(AwsException.class, () -> service.createProfile(badProfile, REGION));
        assertEquals("ValidationException", durEx.getErrorCode());

        ObjectNode badCrl = MAPPER.createObjectNode()
                .put("name", "orphan")
                .put("crlData", Base64.getEncoder().encodeToString("x".getBytes(StandardCharsets.UTF_8)))
                .put("trustAnchorArn", "arn:aws:rolesanywhere:us-east-1:000000000000:trust-anchor/does-not-exist");
        AwsException crlEx = assertThrows(AwsException.class, () -> service.importCrl(badCrl, REGION));
        assertEquals("ResourceNotFoundException", crlEx.getErrorCode());
    }

    @Test
    void rejectedUpdatesDoNotMutateStoredState() {
        TrustAnchor anchor = service.createTrustAnchor(trustAnchorRequest("orig-anchor"), REGION);
        ObjectNode badAnchorUpdate = MAPPER.createObjectNode().put("name", "new-anchor");
        badAnchorUpdate.putObject("source").put("sourceType", "INVALID_TYPE").putObject("sourceData");
        assertThrows(AwsException.class,
                () -> service.updateTrustAnchor(anchor.getTrustAnchorId(), badAnchorUpdate, REGION));
        assertEquals("orig-anchor", service.getTrustAnchor(anchor.getTrustAnchorId(), REGION).getName());

        ObjectNode profileReq = MAPPER.createObjectNode().put("name", "orig-profile");
        profileReq.putArray("roleArns").add("arn:aws:iam::000000000000:role/Demo");
        Profile profile = service.createProfile(profileReq, REGION);
        ObjectNode badProfileUpdate = MAPPER.createObjectNode()
                .put("name", "new-profile")
                .put("durationSeconds", 100);
        assertThrows(AwsException.class,
                () -> service.updateProfile(profile.getProfileId(), badProfileUpdate, REGION));
        assertEquals("orig-profile", service.getProfile(profile.getProfileId(), REGION).getName());

        String crlData = Base64.getEncoder().encodeToString("valid".getBytes(StandardCharsets.UTF_8));
        ObjectNode crlReq = MAPPER.createObjectNode()
                .put("name", "orig-crl")
                .put("crlData", crlData)
                .put("trustAnchorArn", anchor.getTrustAnchorArn());
        Crl crl = service.importCrl(crlReq, REGION);
        ObjectNode badCrlUpdate = MAPPER.createObjectNode()
                .put("name", "new-crl")
                .put("crlData", "!!!not-base64!!!");
        assertThrows(AwsException.class, () -> service.updateCrl(crl.getCrlId(), badCrlUpdate, REGION));
        assertEquals("orig-crl", service.getCrl(crl.getCrlId(), REGION).getName());
    }

    @Test
    void whitespaceOnlyNameRejectedOnUpdateAndMalformedRoleArnsRejected() {
        TrustAnchor anchor = service.createTrustAnchor(trustAnchorRequest("valid-anchor"), REGION);
        ObjectNode wsUpdate = MAPPER.createObjectNode().put("name", "   ");
        assertThrows(AwsException.class,
                () -> service.updateTrustAnchor(anchor.getTrustAnchorId(), wsUpdate, REGION));

        ObjectNode badRoleProfile = MAPPER.createObjectNode().put("name", "bad-role");
        badRoleProfile.putArray("roleArns").add("not-an-arn");
        assertThrows(AwsException.class, () -> service.createProfile(badRoleProfile, REGION));

        ObjectNode badPolicyProfile = MAPPER.createObjectNode().put("name", "bad-policy");
        badPolicyProfile.putArray("roleArns").add("arn:aws:iam::000000000000:role/Demo");
        badPolicyProfile.putArray("managedPolicyArns").add("arn:aws:iam::000000000000:role/NotAPolicy");
        assertThrows(AwsException.class, () -> service.createProfile(badPolicyProfile, REGION));
    }

    @Test
    void paginationSurvivesDeletionAndLargePageSize() {
        service.createTrustAnchor(trustAnchorRequest("a1"), REGION);
        service.createTrustAnchor(trustAnchorRequest("a2"), REGION);
        service.createTrustAnchor(trustAnchorRequest("a3"), REGION);

        RolesAnywhereService.Page<TrustAnchor> page1 = service.listTrustAnchors(REGION, 2, null);
        assertEquals(2, page1.items().size());
        assertNotNull(page1.nextToken());

        // Delete the last element of page 1 before requesting page 2.
        service.deleteTrustAnchor(page1.items().get(1).getTrustAnchorId(), REGION);

        RolesAnywhereService.Page<TrustAnchor> page2 =
                service.listTrustAnchors(REGION, Integer.MAX_VALUE, page1.nextToken());
        assertEquals(1, page2.items().size());
        assertNull(page2.nextToken());
    }

    @Test
    void wrongPartitionArnRejectedAndConcurrentTagUpdatesPreserveKeys() throws Exception {
        TrustAnchor anchor = service.createTrustAnchor(trustAnchorRequest("tag-anchor"), REGION);
        String wrongPartitionArn = anchor.getTrustAnchorArn().replace("arn:aws:", "arn:aws-us-gov:");
        assertThrows(AwsException.class, () -> service.listTagsForResource(wrongPartitionArn));
        ArrayNode tagReq = MAPPER.createArrayNode();
        tagReq.addObject().put("key", "bad").put("value", "1");
        assertThrows(AwsException.class, () -> service.tagResource(wrongPartitionArn, tagReq));
        assertTrue(service.storedResourceTags(REGION, ACCOUNT, wrongPartitionArn).isEmpty());

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<?> f1 = pool.submit(() -> {
                await(start);
                ArrayNode t = MAPPER.createArrayNode();
                t.addObject().put("key", "k1").put("value", "v1");
                service.tagResource(anchor.getTrustAnchorArn(), t);
            });
            Future<?> f2 = pool.submit(() -> {
                await(start);
                ArrayNode t = MAPPER.createArrayNode();
                t.addObject().put("key", "k2").put("value", "v2");
                service.tagResource(anchor.getTrustAnchorArn(), t);
            });
            start.countDown();
            f1.get();
            f2.get();
        } finally {
            pool.shutdownNow();
        }
        assertEquals(Map.of("k1", "v1", "k2", "v2"),
                service.listTagsForResource(anchor.getTrustAnchorArn()));
    }

    @Test
    void profileAliasAndTipConfigurationRoundTrip() {
        ObjectNode req = MAPPER.createObjectNode().put("name", "alias-profile");
        req.putArray("roleArns").add("arn:aws:iam::000000000000:role/Demo");
        req.put("aliasName", "team/app-v1");
        req.putObject("tipConfiguration")
                .put("status", "ENABLED")
                .put("subjectType", "workload")
                .put("subjectSource", "x509Subject/CN");

        Profile created = service.createProfile(req, REGION);
        assertEquals("team/app-v1", created.getAliasName());
        assertTrue(created.getAliasArn().endsWith(":alias/profile/team/app-v1"));
        assertEquals("ENABLED", created.getTipConfiguration().getStatus());
        assertEquals("workload", created.getTipConfiguration().getSubjectType());
        assertEquals("x509Subject/CN", created.getTipConfiguration().getSubjectSource());

        ObjectNode update = MAPPER.createObjectNode().put("aliasName", "team/app-v2");
        Profile updated = service.updateProfile(created.getProfileId(), update, REGION);
        assertEquals("team/app-v2", updated.getAliasName());
        assertEquals("team/app-v1", updated.getPreviousAliasName());
        assertTrue(updated.getAliasArn().endsWith(":alias/profile/team/app-v2"));
        assertNull(service.getProfile(created.getProfileId(), REGION).getPreviousAliasName());

        ObjectNode remove = MAPPER.createObjectNode().put("aliasName", "");
        Profile removed = service.updateProfile(created.getProfileId(), remove, REGION);
        assertEquals("team/app-v2", removed.getPreviousAliasName());
        assertNull(removed.getAliasName());
        assertNull(removed.getAliasArn());
        Profile reread = service.getProfile(created.getProfileId(), REGION);
        assertNull(reread.getAliasName());
        assertNull(reread.getPreviousAliasName());
    }

    @Test
    void createProfileWithEmptyAliasStoresNoAlias() {
        ObjectNode req = MAPPER.createObjectNode().put("name", "no-alias").put("aliasName", "");
        req.putArray("roleArns").add("arn:aws:iam::000000000000:role/Demo");

        Profile created = service.createProfile(req, REGION);
        assertNull(created.getAliasName());
        assertNull(created.getAliasArn());
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted waiting for latch", e);
        }
    }

    @Test
    void tagLimitIsFiftyUserTagsWithValidationException() {
        ObjectNode req = trustAnchorRequest("tag-limit-anchor");
        ArrayNode fiftyTags = req.putArray("tags");
        for (int i = 0; i < 50; i++) {
            fiftyTags.addObject().put("key", "k" + i).put("value", "v" + i);
        }
        TrustAnchor created = service.createTrustAnchor(req, REGION);
        assertEquals(50, service.listTagsForResource(created.getTrustAnchorArn()).size());

        ArrayNode extraTag = MAPPER.createArrayNode();
        extraTag.addObject().put("key", "k50").put("value", "v50");
        AwsException tagEx = assertThrows(AwsException.class,
                () -> service.tagResource(created.getTrustAnchorArn(), extraTag));
        assertEquals("ValidationException", tagEx.getErrorCode());
        assertEquals(400, tagEx.getHttpStatus());
        assertEquals("The resultant tag set must not have more than 50 user tags.", tagEx.getMessage());

        ObjectNode tooManyOnCreate = trustAnchorRequest("too-many-tags-anchor");
        ArrayNode fiftyOneTags = tooManyOnCreate.putArray("tags");
        for (int i = 0; i < 51; i++) {
            fiftyOneTags.addObject().put("key", "k" + i).put("value", "v" + i);
        }
        AwsException createEx = assertThrows(AwsException.class,
                () -> service.createTrustAnchor(tooManyOnCreate, REGION));
        assertEquals("ValidationException", createEx.getErrorCode());
        assertEquals(400, createEx.getHttpStatus());
        assertEquals("The resultant tag set must not have more than 50 user tags.", createEx.getMessage());
    }

    @Test
    void badCertificateDataIsRejectedWithAwsMessage() {
        for (String badCert : List.of("not-a-cert", "-----BEGIN CERTIFICATE-----\nAAAA\n-----END CERTIFICATE-----")) {
            ObjectNode req = MAPPER.createObjectNode().put("name", "bad-cert-anchor");
            ObjectNode source = req.putObject("source");
            source.put("sourceType", "CERTIFICATE_BUNDLE");
            source.putObject("sourceData").put("x509CertificateData", badCert);
            AwsException ex = assertThrows(AwsException.class, () -> service.createTrustAnchor(req, REGION));
            assertEquals("ValidationException", ex.getErrorCode());
            assertEquals(400, ex.getHttpStatus());
            assertEquals("Error creating TrustAnchor. Bad certificate data", ex.getMessage());
        }
    }

    @Test
    void malformedAndMissingTrustAnchorIdReturnExpectedErrors() {
        AwsException malformedEx = assertThrows(AwsException.class,
                () -> service.getTrustAnchor("not-a-uuid", REGION));
        assertEquals("ValidationException", malformedEx.getErrorCode());
        assertEquals(400, malformedEx.getHttpStatus());
        assertTrue(malformedEx.getMessage().contains("[a-f0-9]{8}-([a-z0-9]{4}-){3}[a-z0-9]{12}"));

        AwsException missingEx = assertThrows(AwsException.class,
                () -> service.getTrustAnchor("00000000-0000-0000-0000-000000000000", REGION));
        assertEquals("ResourceNotFoundException", missingEx.getErrorCode());
        assertEquals(404, missingEx.getHttpStatus());
        assertEquals("TrustAnchor not found", missingEx.getMessage());
    }

    @Test
    void x509SanMappingRejectsCnAndAcceptsDnsUriAndNameWildcard() {
        ObjectNode profileReq = MAPPER.createObjectNode().put("name", "san-profile");
        profileReq.putArray("roleArns").add("arn:aws:iam::000000000000:role/Demo");
        Profile profile = service.createProfile(profileReq, REGION);

        ObjectNode badMapping = MAPPER.createObjectNode().put("certificateField", "x509SAN");
        badMapping.putArray("mappingRules").addObject().put("specifier", "CN");
        AwsException ex = assertThrows(AwsException.class,
                () -> service.putAttributeMapping(profile.getProfileId(), badMapping, REGION));
        assertEquals("ValidationException", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
        assertEquals("Unable to validate specifier (CN) on the target (SUBJECT_ALTERNATIVE_NAME)", ex.getMessage());

        ObjectNode validMapping = MAPPER.createObjectNode().put("certificateField", "x509SAN");
        ArrayNode rules = validMapping.putArray("mappingRules");
        rules.addObject().put("specifier", "DNS");
        rules.addObject().put("specifier", "URI");
        rules.addObject().put("specifier", "Name/*");
        Profile mapped = service.putAttributeMapping(profile.getProfileId(), validMapping, REGION);
        assertEquals(3, mappingOf(mapped, "x509SAN").getMappingRules().size());
    }

    @Test
    void x509SanNameWithoutAKeyIsReportedAsNameWildcard() {
        ObjectNode profileReq = MAPPER.createObjectNode().put("name", "san-name-profile");
        profileReq.putArray("roleArns").add("arn:aws:iam::000000000000:role/Demo");
        Profile profile = service.createProfile(profileReq, REGION);

        for (String specifier : List.of("Name", "Name/")) {
            ObjectNode mapping = MAPPER.createObjectNode().put("certificateField", "x509SAN");
            mapping.putArray("mappingRules").addObject().put("specifier", specifier);
            Profile mapped = service.putAttributeMapping(profile.getProfileId(), mapping, REGION);
            assertEquals("Name/*", mappingOf(mapped, "x509SAN").getMappingRules().getFirst()
                    .getSpecifier(), specifier);
        }

        Profile cleared = service.deleteAttributeMapping(profile.getProfileId(), "x509SAN", List.of("Name"), REGION);
        assertNull(mappingOf(cleared, "x509SAN"));
    }

    @Test
    void trustAnchorAndCrlKeepAliasNamesAndCrlDpRevocation() {
        ObjectNode anchorReq = trustAnchorRequest("alias-anchor");
        anchorReq.put("aliasName", "team/anchor-v1").put("crlDpRevocationEnabled", true);
        TrustAnchor anchor = service.createTrustAnchor(anchorReq, REGION);
        assertEquals("team/anchor-v1", anchor.getAliasName());
        assertTrue(anchor.getAliasArn().endsWith(":alias/trust-anchor/team/anchor-v1"));
        assertEquals(Boolean.TRUE, anchor.getCrlDpRevocationEnabled());

        TrustAnchor updated = service.updateTrustAnchor(anchor.getTrustAnchorId(),
                MAPPER.createObjectNode().put("aliasName", "team/anchor-v2").put("crlDpRevocationEnabled", false),
                REGION);
        assertEquals("team/anchor-v2", updated.getAliasName());
        assertEquals("team/anchor-v1", updated.getPreviousAliasName());
        assertEquals(Boolean.FALSE, updated.getCrlDpRevocationEnabled());
        TrustAnchor untouched = service.updateTrustAnchor(anchor.getTrustAnchorId(),
                MAPPER.createObjectNode().put("name", "renamed-anchor"), REGION);
        assertEquals("team/anchor-v2", untouched.getAliasName());
        assertEquals(Boolean.FALSE, untouched.getCrlDpRevocationEnabled());
        assertNull(untouched.getPreviousAliasName());
        TrustAnchor anchorRemoved = service.updateTrustAnchor(anchor.getTrustAnchorId(),
                MAPPER.createObjectNode().put("aliasName", ""), REGION);
        assertNull(anchorRemoved.getAliasName());
        assertNull(anchorRemoved.getAliasArn());
        assertEquals("team/anchor-v2", anchorRemoved.getPreviousAliasName());
        assertNull(service.getTrustAnchor(anchor.getTrustAnchorId(), REGION).getPreviousAliasName());

        ObjectNode crlReq = MAPPER.createObjectNode().put("name", "alias-crl")
                .put("crlData", "AAAA").put("trustAnchorArn", anchor.getTrustAnchorArn())
                .put("aliasName", "team/crl-v1");
        Crl crl = service.importCrl(crlReq, REGION);
        assertEquals("team/crl-v1", crl.getAliasName());
        assertTrue(crl.getAliasArn().endsWith(":alias/crl/team/crl-v1"));
        Crl renamed = service.updateCrl(crl.getCrlId(), MAPPER.createObjectNode().put("aliasName", "team/crl-v2"), REGION);
        assertEquals("team/crl-v2", renamed.getAliasName());
        assertEquals("team/crl-v1", renamed.getPreviousAliasName());
        assertNull(service.getCrl(crl.getCrlId(), REGION).getPreviousAliasName());
        Crl crlRemoved = service.updateCrl(crl.getCrlId(), MAPPER.createObjectNode().put("aliasName", ""), REGION);
        assertNull(crlRemoved.getAliasName());
        assertNull(crlRemoved.getAliasArn());
        assertEquals("team/crl-v2", crlRemoved.getPreviousAliasName());
    }

    @Test
    void tooManyRoleArnsReturnsStandardLengthMessage() {
        ObjectNode req = MAPPER.createObjectNode().put("name", "too-many-roles");
        ArrayNode roleArns = req.putArray("roleArns");
        for (int i = 0; i < 251; i++) {
            roleArns.add("arn:aws:iam::000000000000:role/Role" + i);
        }
        AwsException ex = assertThrows(AwsException.class, () -> service.createProfile(req, REGION));
        assertEquals("ValidationException", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
        List<String> listed = new ArrayList<>();
        for (int i = 0; i < 251; i++) {
            listed.add("arn:aws:iam::000000000000:role/Role" + i);
        }
        assertEquals(
                "1 validation error detected: Value '[" + String.join(", ", listed) + "]' at 'roleArns' failed to "
                        + "satisfy constraint: Member must have length less than or equal to 250",
                ex.getMessage());
    }

    @Test
    void concurrentNotificationUpdatesAndTagWithUpdatePreserveBothChanges() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int i = 0; i < 20; i++) {
                TrustAnchor anchor = service.createTrustAnchor(trustAnchorRequest("notif-anchor-" + i), REGION);
                int caThreshold = 10 + i;
                int eeThreshold = 20 + i;
                CountDownLatch notifStart = new CountDownLatch(1);
                Future<?> fCa = pool.submit(() -> {
                    await(notifStart);
                    ObjectNode req = MAPPER.createObjectNode().put("trustAnchorId", anchor.getTrustAnchorId());
                    req.putArray("notificationSettings").addObject()
                            .put("enabled", true)
                            .put("event", "CA_CERTIFICATE_EXPIRY")
                            .put("threshold", caThreshold);
                    service.putNotificationSettings(req, REGION);
                });
                Future<?> fEe = pool.submit(() -> {
                    await(notifStart);
                    ObjectNode req = MAPPER.createObjectNode().put("trustAnchorId", anchor.getTrustAnchorId());
                    req.putArray("notificationSettings").addObject()
                            .put("enabled", true)
                            .put("event", "END_ENTITY_CERTIFICATE_EXPIRY")
                            .put("threshold", eeThreshold);
                    service.putNotificationSettings(req, REGION);
                });
                notifStart.countDown();
                fCa.get();
                fEe.get();

                TrustAnchor afterNotif = service.getTrustAnchor(anchor.getTrustAnchorId(), REGION);
                int actualCa = afterNotif.getNotificationSettings().stream()
                        .filter(s -> "CA_CERTIFICATE_EXPIRY".equals(s.getEvent()))
                        .findFirst().orElseThrow().getThreshold();
                int actualEe = afterNotif.getNotificationSettings().stream()
                        .filter(s -> "END_ENTITY_CERTIFICATE_EXPIRY".equals(s.getEvent()))
                        .findFirst().orElseThrow().getThreshold();
                assertEquals(caThreshold, actualCa);
                assertEquals(eeThreshold, actualEe);

                CountDownLatch updateStart = new CountDownLatch(1);
                String renamed = "renamed-" + i;
                Future<?> fUpdate = pool.submit(() -> {
                    await(updateStart);
                    service.updateTrustAnchor(anchor.getTrustAnchorId(),
                            MAPPER.createObjectNode().put("name", renamed), REGION);
                });
                Future<?> fTag = pool.submit(() -> {
                    await(updateStart);
                    ArrayNode tags = MAPPER.createArrayNode();
                    tags.addObject().put("key", "env").put("value", "prod-" + renamed);
                    service.tagResource(anchor.getTrustAnchorArn(), tags);
                });
                updateStart.countDown();
                fUpdate.get();
                fTag.get();

                assertEquals(renamed, service.getTrustAnchor(anchor.getTrustAnchorId(), REGION).getName());
                assertEquals(Map.of("env", "prod-" + renamed),
                        service.listTagsForResource(anchor.getTrustAnchorArn()));
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void concurrentAttributeMappingsAndUpdateWithEnablePreserveBothChanges() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int i = 0; i < 20; i++) {
                ObjectNode profileReq = MAPPER.createObjectNode().put("name", "concurrent-profile-" + i);
                profileReq.putArray("roleArns").add("arn:aws:iam::000000000000:role/Demo");
                Profile profile = service.createProfile(profileReq, REGION);

                CountDownLatch mapStart = new CountDownLatch(1);
                Future<?> fSubject = pool.submit(() -> {
                    await(mapStart);
                    ObjectNode req = MAPPER.createObjectNode().put("certificateField", "x509Subject");
                    req.putArray("mappingRules").addObject().put("specifier", "CN");
                    service.putAttributeMapping(profile.getProfileId(), req, REGION);
                });
                Future<?> fIssuer = pool.submit(() -> {
                    await(mapStart);
                    ObjectNode req = MAPPER.createObjectNode().put("certificateField", "x509Issuer");
                    req.putArray("mappingRules").addObject().put("specifier", "OU");
                    service.putAttributeMapping(profile.getProfileId(), req, REGION);
                });
                mapStart.countDown();
                fSubject.get();
                fIssuer.get();

                Profile afterMap = service.getProfile(profile.getProfileId(), REGION);
                assertEquals("CN", mappingOf(afterMap, "x509Subject").getMappingRules().getFirst().getSpecifier());
                assertEquals("OU", mappingOf(afterMap, "x509Issuer").getMappingRules().getFirst().getSpecifier());
                assertTrue(afterMap.getAttributeMappings().stream()
                        .anyMatch(m -> "x509Subject".equals(m.getCertificateField())));
                assertTrue(afterMap.getAttributeMappings().stream()
                        .anyMatch(m -> "x509Issuer".equals(m.getCertificateField())));

                CountDownLatch updateStart = new CountDownLatch(1);
                String renamed = "updated-profile-" + i;
                Future<?> fUpdate = pool.submit(() -> {
                    await(updateStart);
                    service.updateProfile(profile.getProfileId(),
                            MAPPER.createObjectNode().put("name", renamed), REGION);
                });
                Future<?> fEnable = pool.submit(() -> {
                    await(updateStart);
                    service.enableProfile(profile.getProfileId(), REGION);
                });
                updateStart.countDown();
                fUpdate.get();
                fEnable.get();

                Profile afterUpdate = service.getProfile(profile.getProfileId(), REGION);
                assertEquals(renamed, afterUpdate.getName());
                assertTrue(afterUpdate.isEnabled());
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private ObjectNode trustAnchorRequest(String name) {
        ObjectNode req = MAPPER.createObjectNode().put("name", name);
        ObjectNode source = req.putObject("source");
        source.put("sourceType", "CERTIFICATE_BUNDLE");
        source.putObject("sourceData")
                .put("x509CertificateData", TEST_CERTIFICATE_PEM);
        return req;
    }

    /** The mapping of {@code field} on {@code profile}; null where it has none. */
    private static AttributeMapping mappingOf(Profile profile, String field) {
        return profile.getAttributeMappings().stream()
                .filter(mapping -> field.equals(mapping.getCertificateField()))
                .findFirst().orElse(null);
    }
}
