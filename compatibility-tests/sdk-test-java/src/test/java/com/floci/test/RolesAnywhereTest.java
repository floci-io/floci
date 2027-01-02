package com.floci.test;

import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.services.rolesanywhere.RolesAnywhereClient;
import software.amazon.awssdk.services.rolesanywhere.model.AttributeMapping;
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
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RolesAnywhereTest {

    private static final String TEST_CERTIFICATE_PEM = String.join("\n",
            "-----BEGIN CERTIFICATE-----",
            "MIIC9DCCAdygAwIBAgIUfzabzD8tJ09yniczWJ44kUZYWkAwDQYJKoZIhvcNAQEL",
            "BQAwGTEXMBUGA1UEAwwOZmxvY2ktZG1zLXRlc3QwIBcNMjYxMjA0MDk1MjQ4WhgP",
            "MjEyNjExMTAwOTUyNDhaMBkxFzAVBgNVBAMMDmZsb2NpLWRtcy10ZXN0MIIBIjAN",
            "BgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEAwEHVZstYNZkxX7NTJlTVtN2nW+zH",
            "JVBBatmvj1zTABrltJze1Ue1qSkWQt1Tr2+YAxM74cGj4x+f8DVjCjv1apWylaZw",
            "rVrTSly7SNC0LUXcj1GBmyblNHlQADrgMN8gG0hvjcr3cTlBgofNVAcMjWozCr0B",
            "DCH5mS0lYK+Ue8F96xgkhuIIMD23G/eK9iFi6Iglq9y7kmLx/51Qq8dX0v7KmSWe",
            "fUjfvZYUfTe+1wheE0w7DqxOx7NxmtwbpdMV8MauHD8mJpOBTIb/Se684POwm2n+",
            "bKUe0fFtolePb84p5E5ygFokpavBJvFYZkNGwST9GQjBmTHuhh1jXG2pUQIDAQAB",
            "ozIwMDAdBgNVHQ4EFgQUxsp1n5i+NT4QZYrTjvM/i97p+qswDwYDVR0TAQH/BAUw",
            "AwEB/zANBgkqhkiG9w0BAQsFAAOCAQEAG9zQOyfzKTQe8JhySyrVleUdtiIcwwfL",
            "92DVu0HPciz5stlULtPuc40Y2kpIwWjCkFA+gP26W/h9tEYL0nMoKEYoD8Rnxuw+",
            "8GXZrMI2cGYTXuberP5vTnRmcUUuyjVx4Ewd0FhZKFl9tlkdDUWAfyG0nN1b8yGC",
            "TDohLdOgEQBkpvwwhi/liTJZgGd2IDums1E2wkgvOnYWxAZwVzECFbLJPrRvhCfu",
            "eJEDR/wl9qt+TI8+F3R+6WOqdlG1gy8gEtxH/q2Gpii/6oM1sig8Q/XUlKIdEQ9T",
            "WjMC6tpZFTPj5/7onCJQx/lu6aM5rGd8w+5yDDXlRJok3kXIHzBLMw==",
            "-----END CERTIFICATE-----") + "\n";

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
                                    .x509CertificateData(TEST_CERTIFICATE_PEM)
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
                // A profile starts with the subject, issuer and SAN mappings the user guide gives by default, and the
                // put replaces the subject's.
                List<AttributeMapping> mappings = client.getProfile(r -> r.profileId(finalProfileId)).profile()
                        .attributeMappings();
                assertEquals(3, mappings.size());
                assertEquals(List.of("CN"), mappings.stream()
                        .filter(mapping -> mapping.certificateField() == CertificateField.X509_SUBJECT)
                        .flatMap(mapping -> mapping.mappingRules().stream())
                        .map(MappingRule::specifier)
                        .toList());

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
