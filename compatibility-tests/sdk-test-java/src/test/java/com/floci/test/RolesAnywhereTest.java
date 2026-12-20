package com.floci.test;

import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.services.rolesanywhere.RolesAnywhereClient;
import software.amazon.awssdk.services.rolesanywhere.model.CertificateField;
import software.amazon.awssdk.services.rolesanywhere.model.CreateProfileResponse;
import software.amazon.awssdk.services.rolesanywhere.model.CreateTrustAnchorResponse;
import software.amazon.awssdk.services.rolesanywhere.model.ImportCrlResponse;
import software.amazon.awssdk.services.rolesanywhere.model.MappingRule;
import software.amazon.awssdk.services.rolesanywhere.model.Source;
import software.amazon.awssdk.services.rolesanywhere.model.SourceData;
import software.amazon.awssdk.services.rolesanywhere.model.Tag;
import software.amazon.awssdk.services.rolesanywhere.model.TrustAnchorType;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RolesAnywhereTest {

    @Test
    void trustAnchorProfileAndCrlLifecycle() {
        try (RolesAnywhereClient client = TestFixtures.rolesAnywhereClient()) {
            String suffix = UUID.randomUUID().toString().substring(0, 8);
            String anchorName = "anchor-" + suffix;

            CreateTrustAnchorResponse createdAnchor = client.createTrustAnchor(r -> r
                    .name(anchorName)
                    .source(Source.builder()
                            .sourceType(TrustAnchorType.CERTIFICATE_BUNDLE)
                            .sourceData(SourceData.builder()
                                    .x509CertificateData("-----BEGIN CERTIFICATE-----\nAAAA\n-----END CERTIFICATE-----")
                                    .build())
                            .build())
                    .tags(Tag.builder().key("env").value("test").build()));
            String anchorId = createdAnchor.trustAnchor().trustAnchorId();
            String anchorArn = createdAnchor.trustAnchor().trustAnchorArn();
            String profileId = null;
            String crlId = null;
            try {
                assertNotNull(anchorId);
                assertFalse(createdAnchor.trustAnchor().enabled());

                assertTrue(client.enableTrustAnchor(r -> r.trustAnchorId(anchorId)).trustAnchor().enabled());
                assertEquals(1, client.listTagsForResource(r -> r.resourceArn(anchorArn)).tags().size());

                CreateProfileResponse createdProfile = client.createProfile(r -> r
                        .name("profile-" + suffix)
                        .roleArns("arn:aws:iam::000000000000:role/TestRole")
                        .durationSeconds(1800));
                profileId = createdProfile.profile().profileId();
                assertNotNull(profileId);
                assertEquals(1800, createdProfile.profile().durationSeconds());

                String finalProfileId = profileId;
                client.putAttributeMapping(r -> r
                        .profileId(finalProfileId)
                        .certificateField(CertificateField.X509_SUBJECT)
                        .mappingRules(MappingRule.builder().specifier("CN").build()));
                assertEquals(1, client.getProfile(r -> r.profileId(finalProfileId)).profile().attributeMappings().size());

                ImportCrlResponse createdCrl = client.importCrl(r -> r
                        .name("crl-" + suffix)
                        .trustAnchorArn(anchorArn)
                        .crlData(SdkBytes.fromString("dummy-crl", StandardCharsets.UTF_8)));
                crlId = createdCrl.crl().crlId();
                assertNotNull(crlId);

                assertNotNull(client.listSubjects(r -> {}).subjects());
            } finally {
                if (crlId != null) {
                    String id = crlId;
                    client.deleteCrl(r -> r.crlId(id));
                }
                if (profileId != null) {
                    String id = profileId;
                    client.deleteAttributeMapping(r -> r
                            .profileId(id)
                            .certificateField(CertificateField.X509_SUBJECT));
                    client.deleteProfile(r -> r.profileId(id));
                }
                client.deleteTrustAnchor(r -> r.trustAnchorId(anchorId));
            }
        }
    }
}
