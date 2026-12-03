package io.floci.aws.services.iam.model;

import io.floci.aws.core.storage.StorageJson;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** A customer-managed policy survives the file storages' JSON form, versions and dates included. */
class IamPolicyStorageRoundTripTest {

    private final ObjectMapper mapper = StorageJson.mapper();

    @Test
    void aStoredPolicyReadsBackWithItsVersions() {
        PolicyVersion v3 = new PolicyVersion("v3", "{\"Version\":\"2012-10-17\",\"Statement\":[]}", true,
                Instant.parse("2026-11-30T10:15:30.123456Z"));
        IamPolicy policy = new IamPolicy("ANPAFIXTURE", "deploy", "/team/",
                "arn:aws:iam::000000000000:policy/team/deploy", "deploy access", v3,
                Instant.parse("2026-01-02T03:04:05Z"), Instant.parse("2026-11-30T10:15:30.123456Z"));
        policy.getTags().put("owner", "platform");

        IamPolicy restored = mapper.readValue(mapper.writeValueAsString(policy), IamPolicy.class);

        assertEquals(policy.getPolicyName(), restored.getPolicyName());
        assertEquals(policy.getArn(), restored.getArn());
        assertEquals("v3", restored.getDefaultVersionId());
        assertEquals(policy.getDefaultDocument(), restored.getDefaultDocument());
        assertEquals(policy.getVersions().keySet(), restored.getVersions().keySet());
        assertEquals(v3.getCreateDate(), restored.getVersions().get("v3").getCreateDate());
        assertEquals(policy.getCreateDate(), restored.getCreateDate());
        assertEquals(policy.getUpdateDate(), restored.getUpdateDate());
        assertEquals(policy.getTags(), restored.getTags());
    }
}
