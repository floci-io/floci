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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;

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

        ObjectNode mappingReq = MAPPER.createObjectNode().put("certificateField", "x509Subject");
        ArrayNode rules = mappingReq.putArray("mappingRules");
        rules.addObject().put("specifier", "CN");
        rules.addObject().put("specifier", "OU");
        Profile mapped = service.putAttributeMapping(created.getProfileId(), mappingReq, REGION);
        assertEquals(1, mapped.getAttributeMappings().size());
        AttributeMapping mapping = mapped.getAttributeMappings().getFirst();
        assertEquals(2, mapping.getMappingRules().size());

        Profile partialDelete = service.deleteAttributeMapping(
                created.getProfileId(), "x509Subject", List.of("OU"), REGION);
        assertEquals(1, partialDelete.getAttributeMappings().getFirst().getMappingRules().size());
        assertEquals("CN", partialDelete.getAttributeMappings().getFirst().getMappingRules().getFirst().getSpecifier());

        Profile fullDelete = service.deleteAttributeMapping(
                created.getProfileId(), "x509Subject", List.of(), REGION);
        assertTrue(fullDelete.getAttributeMappings().isEmpty());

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

    private ObjectNode trustAnchorRequest(String name) {
        ObjectNode req = MAPPER.createObjectNode().put("name", name);
        ObjectNode source = req.putObject("source");
        source.put("sourceType", "CERTIFICATE_BUNDLE");
        source.putObject("sourceData")
                .put("x509CertificateData", "-----BEGIN CERTIFICATE-----\nAAAA\n-----END CERTIFICATE-----");
        return req;
    }
}
